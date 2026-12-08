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
        // Calendar day remains the pool/review boundary. Runtime context uses a
        // sliding 24-hour window; outstanding old material stays addressable by
        // source/draft/thread IDs instead of holding entire old days in context.
        var cut = (now - 24 * 60 * 60_000L).coerceAtLeast(0)
        // Adjacent turns are also a continuing conversation: a 23:58 answer
        // followed by a fresh 00:01 request is not the same sentAt chain. Keep
        // at most the last two user turns from the previous half hour, together
        // with their answers/tools. The regular context budget still compresses
        // them. This anchor is recomputed per request, never accumulated indefinitely.
        val lastBefore = scalar("SELECT max(timestamp) FROM messages WHERE chatId=? AND sender='user' AND timestamp<? AND timestamp>=?", chat, cut, cut - 30 * 60_000L)
        val firstAfter = scalar("SELECT min(timestamp) FROM messages WHERE chatId=? AND sender='user' AND timestamp>=?", chat, cut)
        if (lastBefore != null && (firstAfter ?: now) - lastBefore in 0..30 * 60_000L) {
            scalar("SELECT min(timestamp) FROM (SELECT timestamp FROM messages WHERE chatId=? AND sender='user' AND timestamp<? AND timestamp>=? ORDER BY timestamp DESC,orderIndex DESC LIMIT 2)", chat, cut, cut - 30 * 60_000L)?.let { cut = it }
        }
        // A request begun before the moving boundary keeps its response/tool chain.
        val began = scalar("SELECT sentAt FROM messages WHERE chatId=? AND timestamp>=? AND sender!='summary' ORDER BY timestamp,orderIndex LIMIT 1", chat, cut)
        if (began != null && began in 1 until cut) {
            scalar("SELECT timestamp FROM messages WHERE chatId=? AND sender='user' AND timestamp<=? ORDER BY timestamp DESC,orderIndex DESC LIMIT 1", chat, began)?.let { cut = it }
        }
        return cut
    }
    fun latestSummary(chat: String, cut: Long, upTo: Long = Long.MAX_VALUE): Long? = scalar(
        "SELECT max(m.timestamp) FROM messages m JOIN dm_summary s ON s.chat=m.chatId AND s.at=m.timestamp WHERE m.chatId=? AND m.sender='summary' AND s.source_start>=? AND m.timestamp<=?",
        chat, cut, upTo)

    fun filter(chat: String, rows: List<ChatMessage>, cut: Long?): List<ChatMessage> {
        if (cut == null) return rows
        return rows.filter { row -> row.timestamp >= cut && (row.sender != "summary" ||
            scalar("SELECT source_start FROM dm_summary WHERE chat=? AND at=?", chat, row.timestamp)?.let { it >= cut } == true) }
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
        val today = DailyMemoryContract.day(now, requireNotNull(store.config(actor)).getString("zone"))
        val pending = db.query("SELECT id,day FROM dm_draft WHERE actor=? AND day<? AND state IN ('pending','deferred') ORDER BY day,id LIMIT 3", arrayOf<Any>(actor, today)).use { c ->
            JSONArray().apply { while (c.moveToNext()) put(JSONObject().put("id", c.getString(0)).put("day", c.getString(1))) }
        }
        val count = scalar("SELECT count(*) FROM dm_draft WHERE actor=? AND day<? AND state IN ('pending','deferred')", actor, today) ?: 0L
        val midnight = LocalDate.parse(today).atStartOfDay(ZoneId.of(requireNotNull(store.config(actor)).getString("zone"))).toInstant().toEpochMilli()
        val raw = db.query("SELECT m.chatId,m.messageId,m.timestamp FROM dm_dirty d JOIN messages m ON m.messageId=d.message WHERE d.actor=? AND d.captured<d.generation AND m.timestamp<? ORDER BY m.timestamp,d.message LIMIT 3", arrayOf<Any>(actor, midnight)).use { c ->
            JSONArray().apply { while (c.moveToNext()) put(JSONObject().put("chat", c.getString(0)).put("message", c.getLong(1)).put("at", c.getLong(2))) }
        }
        return RuntimeContextSections(
            instructions = "\n[记忆使用规则]\n" + DailyMemoryContract.instructions + "\n" + DailyMemoryThreads.rules + "\n" + DailyMemoryRevisionReview.rules +
                "\n超出最近24小时的内容仍可按主题检索或用companion_memory/source及原消息索引取回；未整理的原话也不会删除。摘要须具有本次时间窗的来源范围。前日未决索引只表示待核实，不能当已确认事实；当日池不默认注入。\n",
            state = "\n记忆交接：" + JSONObject().put("today", today).put("context_from", cut ?: JSONObject.NULL)
                .put("handoff", if (cut == null) "尚未接管" else "最近24小时上下文，加正在继续的话题衔接；日期不作为聊天清空开关")
                .put("revision_reviews",DailyMemoryRevisionReview(db).page(actor,limit=3))
                .put("unfinished_carry", DailyMemoryThreads(db).carry(actor,now)).put("older_unresolved", count).put("older_lookup_only", pending).put("older_raw_pending", raw)
                .put("older_raw_lookup", "原日期材料尚在收集，可用group_chat action=history_message、chat_id=chat、message_at=at、part=body、offset=0起读；不是今天新发生，也不恢复过去的权限或动作").toString() + "\n")
    }
}
