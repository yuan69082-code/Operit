package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatMessage
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Only the runtime projection changes. Raw chats, old summaries and lookup
 * locators remain stored; restoring history never restores execution authority. */
internal class DailyMemoryContext(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    private val store = DailyMemoryStore(db)
    private fun scalar(sql: String, vararg args: Any): Long? = db.query(sql, args).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }
    fun boundary(chat: String, now: Long = System.currentTimeMillis()): Long? {
        val actor = store.routesChat(chat) ?: return null
        requireNotNull(store.config(actor))
        // A moving wall-clock cut invalidated an already committed summary as soon as
        // its oldest source crossed 24 hours, reloading the raw day on the next turn.
        // Use the durable summary marker; request budgets control size, not source age.
        return latestSummary(chat, 0L, now) ?: 0L
    }
    fun latestSummary(chat: String, cut: Long, upTo: Long = Long.MAX_VALUE): Long? = scalar(
        "SELECT max(m.timestamp) FROM messages m JOIN dm_summary s ON s.chat=m.chatId AND s.at=m.timestamp WHERE m.chatId=? AND m.sender='summary' AND m.timestamp>=? AND m.timestamp<=?",
        chat, cut, upTo)

    fun filter(chat: String, rows: List<ChatMessage>, cut: Long?): List<ChatMessage> {
        if (cut == null) return rows
        return rows.filter { row -> row.timestamp >= cut && (row.sender != "summary" ||
            scalar("SELECT 1 FROM dm_summary WHERE chat=? AND at=? AND digest=?", chat, row.timestamp,
                DailyMemoryContract.hash(row.content)) == 1L) }
    }
    fun summary(chat: String, saved: ChatMessage, sources: List<ChatMessage>?) {
        if (store.routesChat(chat) == null || sources.isNullOrEmpty()) return
        val start = sources.minOf { row ->
            if (row.sender == "summary") scalar("SELECT source_start FROM dm_summary WHERE chat=? AND at=?", chat, row.timestamp) ?: 0L
            else row.timestamp
        }
        db.execSQL("INSERT OR REPLACE INTO dm_summary(chat,at,source_start,digest) VALUES(?,?,?,?)",
            arrayOf<Any>(chat, saved.timestamp, start, DailyMemoryContract.hash(saved.content)))
    }
    fun sections(actor: String, chat: String, now: Long = System.currentTimeMillis()): RuntimeContextSections {
        if (store.routesChat(chat) != actor) return RuntimeContextSections()
        val cut = boundary(chat, now)
        val config = requireNotNull(store.config(actor))
        val collecting = config.getInt("pool_enabled") == 1
        val today = DailyMemoryContract.day(now, config.getString("zone"))
        val pending = db.query("SELECT id,day FROM dm_draft WHERE actor=? AND day<? AND state IN ('pending','deferred') ORDER BY day,id LIMIT 3", arrayOf<Any>(actor, today)).use { c ->
            JSONArray().apply { while (c.moveToNext()) put(JSONObject().put("id", c.getString(0)).put("day", c.getString(1))) }
        }
        val count = scalar("SELECT count(*) FROM dm_draft WHERE actor=? AND day<? AND state IN ('pending','deferred')", actor, today) ?: 0L
        val midnight = LocalDate.parse(today).atStartOfDay(ZoneId.of(config.getString("zone"))).toInstant().toEpochMilli()
        val raw = if (!collecting) JSONArray() else db.query("SELECT m.chatId,m.messageId,m.timestamp FROM dm_dirty d JOIN messages m ON m.messageId=d.message WHERE d.actor=? AND d.captured<d.generation AND m.timestamp<? ORDER BY m.timestamp,d.message LIMIT 3", arrayOf<Any>(actor, midnight)).use { c ->
            JSONArray().apply { while (c.moveToNext()) put(JSONObject().put("chat", c.getString(0)).put("message", c.getLong(1)).put("at", c.getLong(2))) }
        }
        return RuntimeContextSections(
            instructions = "\n[记忆使用规则]\n" + DailyMemoryContract.instructions +
                "\n跨日衔接沿用thread_id，复核到期不等于解决；关联修订用revision_reviews。完整表格与复核规则按需查companion_memory contract。" +
                "\n聊天携带最新有效摘要、最近原话及按需检索材料，受本轮总预算约束，不按24小时重装全文。需要旧细节先用companion_memory/source或原消息索引核对；未整理的原话也可查，不能凭索引标题猜测。前日未决索引只表示待核实，不能当已确认事实；当日池不默认注入。\n",
            state = "\n记忆交接：" + JSONObject().put("today", today).put("context_from", cut ?: JSONObject.NULL)
                .put("handoff", if (cut == null) "尚未接管" else "有效摘要加近期原话，按篇幅携带；跨日保留话题衔接，旧原话按需回查")
                .put("revision_reviews",DailyMemoryRevisionReview(db).page(actor,limit=3))
                .put("unfinished_carry", DailyMemoryThreads(db).carry(actor,now)).put("older_unresolved", count).put("older_lookup_only", pending).put("older_raw_pending", raw)
                .put("older_raw_lookup", if (!collecting) "今日池自动新增已关闭。已有草稿可继续整理，仍可直接保存正式记忆。不要补收、重试或代用户开启。"
                    else "原日期材料尚在收集，可用group_chat action=history_message、chat_id=chat、message_at=at、part=body、offset=0起读；不是今天新发生，也不恢复过去的权限或动作").toString() + "\n")
    }
}
