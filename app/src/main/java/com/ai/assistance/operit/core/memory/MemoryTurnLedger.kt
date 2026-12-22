package com.ai.assistance.operit.core.memory

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.companion.InternalStateFrame
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Bounded private receipts, never an event source or another memory archive. A frame
 * exists here only once the provider has begun responding to that projection. */
internal class MemoryTurnLedger(private val db: SupportSQLiteDatabase) {
    constructor(context: Context) : this(AppDatabase.getDatabase(context).openHelper.writableDatabase)
    companion object {
        fun install(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS dm_attention_turn(
                actor TEXT NOT NULL, chat TEXT NOT NULL, frame TEXT NOT NULL, at INTEGER NOT NULL,
                wake INTEGER NOT NULL, payload TEXT NOT NULL, reply TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(actor,chat,frame))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_attention_order ON dm_attention_turn(actor,at DESC)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS dm_attention_seen(
                actor TEXT NOT NULL, uuid TEXT NOT NULL, seen INTEGER NOT NULL, surfaced INTEGER NOT NULL,
                PRIMARY KEY(actor,uuid))""")
            db.execSQL("CREATE INDEX IF NOT EXISTS dm_seek_actor ON dm_search(actor,id)")
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS dm_attention_forget AFTER DELETE ON chats
                BEGIN DELETE FROM dm_attention_turn WHERE chat=OLD.id; END""")
        }

        suspend fun record(context: Context, frame: InternalStateFrame, reply: String? = null) {
            if (!frame.dailyMemory) return
            withContext(Dispatchers.IO) {
                try {
                    val ledger = MemoryTurnLedger(context)
                    if (DailyMemoryStore(ledger.db).routesChat(frame.chatId) != frame.roleId) return@withContext
                    if (reply == null) ledger.provided(frame)
                    else if (!frame.memoryWake) ledger.answer(frame, reply)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    // Diagnostics can never trigger a chat retry or a second business action.
                    AppLogger.w("MemoryTurn", "本轮查看未能记录 " + failure.javaClass.simpleName)
                }
            }
        }

        fun projection(frame: InternalStateFrame): JSONObject {
            val rows = mutableListOf<JSONObject>()
            for (source in frame.materialSources.values) {
                val item = JSONObject(source)
                if (item.optString("owner") != frame.roleId || item.optString("status") != "retrieved") continue
                val locator = item.optJSONObject("locator") ?: continue
                val row = when {
                    item.optString("selection_reason") == "STANDING_CONCERN" -> {
                        val note = JSONObject(item.getString("text"))
                        JSONObject().put("lane", "concern").put("title", note.getString("brief"))
                            .put("reference", locator.getString("kind") + ":" + locator.getString("id"))
                            .put("revision", locator.getInt("version")).put("why", if (note.optBoolean("pinned")) "常驻便签" else "当前未结的关注")
                            .put("related_to", note.optString("progress"))
                    }
                    item.has("memory_lane") -> JSONObject().put("lane", item.getString("memory_lane"))
                        .put("uuid", locator.getString("uuid")).put("revision", locator.getInt("revision"))
                        .put("why", item.getString("why")).put("title", item.getString("title"))
                        .put("related_to", item.optString("related_to")).put("relation", item.optString("relation"))
                        .put("at", item.getLong("at"))
                    else -> continue
                }
                rows.add(row.put("tokens", ChatUtils.estimateTokenCount(source)))
            }
            val decisions = (frame.materialDecisions + frame.attachmentDecisions).map { JSONObject(it) }
                .filter { it.optString("type") == "memory_record" || it.optString("selection_reason") == "STANDING_CONCERN" ||
                    it.optString("type") == "saved_chat_excerpt" && it.optString("reason").startsWith("duplicate_of:material:daily:") ||
                    it.optString("lane") == "extra_information_memory" }
            val duplicates = decisions.count { !it.optBoolean("selected") && it.optString("reason").startsWith("duplicate_of") }
            val omitted = decisions.count { !it.optBoolean("selected") } - duplicates
            for (d in decisions) if (d.optString("lane") == "extra_information_memory" && d.optBoolean("selected")) {
                val locator = d.getJSONObject("locator")
                rows.add(JSONObject().put("lane", "related").put("title", "自动附加节选")
                    .put("why", "本轮附加的相关记忆").put("uuid", locator.getString("uuid"))
                    .put("revision", locator.getInt("revision")).put("tokens", d.optLong("tokens")))
            }
            val active = frame.memoryReads.map { JSONObject(it) }
            return JSONObject().put("rows", JSONArray(rows + active)).put("duplicates", duplicates)
                .put("omitted", omitted).put("tokens", rows.sumOf { it.optLong("tokens") })
                .put("tool_tokens", active.sumOf { it.optLong("tokens") })
        }
    }

    fun provided(frame: InternalStateFrame) = DailyMemoryStore(db).transaction {
        val data = projection(frame)
        val actor = frame.roleId
        // Continuations may rotate old source bindings out of the frame. Keep the initial
        // automatic selection and replace only the cumulative, verified tool reads.
        val prior = db.query("SELECT payload FROM dm_attention_turn WHERE actor=? AND chat=? AND frame=?",
            arrayOf<Any>(actor, frame.chatId, frame.id)).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
        val rows = data.getJSONArray("rows").memoryRows()
        if (prior == null) {
            db.execSQL("INSERT INTO dm_attention_turn(actor,chat,frame,at,wake,payload) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(actor, frame.chatId, frame.id, frame.at, if (frame.memoryWake) 1 else 0, data.toString()))
        } else {
            val initial = prior.getJSONArray("rows").memoryRows().filter { it.getString("lane") != "active" }
            prior.put("rows", JSONArray(initial + rows.filter { it.getString("lane") == "active" }))
                .put("tool_tokens", data.getLong("tool_tokens"))
            db.execSQL("UPDATE dm_attention_turn SET payload=? WHERE actor=? AND chat=? AND frame=?",
                arrayOf<Any>(prior.toString(), actor, frame.chatId, frame.id))
        }
        for (row in rows.distinctBy { it.optString("uuid") }) {
            if (!row.has("uuid")) continue
            val id = row.getString("uuid")
            db.execSQL("INSERT OR IGNORE INTO dm_attention_seen(actor,uuid,seen,surfaced) VALUES(?,?,0,0)", arrayOf<Any>(actor, id))
            val natural = if (row.getString("lane") == "natural") frame.at else 0L
            db.execSQL("UPDATE dm_attention_seen SET seen=max(seen,?),surfaced=max(surfaced,?) WHERE actor=? AND uuid=?",
                arrayOf<Any>(frame.at, natural, actor, id))
        }
        db.execSQL("""DELETE FROM dm_attention_turn WHERE actor=? AND rowid NOT IN
            (SELECT rowid FROM dm_attention_turn WHERE actor=? ORDER BY at DESC,rowid DESC LIMIT 48)""", arrayOf<Any>(actor, actor))
        db.execSQL("""DELETE FROM dm_attention_seen WHERE actor=? AND (seen<? OR rowid NOT IN
            (SELECT rowid FROM dm_attention_seen WHERE actor=? ORDER BY surfaced DESC,seen DESC LIMIT 512))""",
            arrayOf<Any>(actor, frame.at - NaturalMemory.REPEAT, actor))
    }.also { MemoryReplica.changes.incrementAndGet() }

    fun answer(frame: InternalStateFrame, reply: String) {
        val spoken = DailyMemorySourceFilter.read(reply, 0, "", end = true).spans.asSequence()
            .map { it.text.trim() }.filter { it.isNotEmpty() && !DailyMemorySourceFilter.mechanical("assistant", it) }
            .joinToString("\n").take(360)
        db.execSQL("UPDATE dm_attention_turn SET reply=? WHERE actor=? AND chat=? AND frame=? AND wake=0",
            arrayOf<Any>(spoken, frame.roleId, frame.chatId, frame.id))
        MemoryReplica.changes.incrementAndGet()
    }

    fun recent(actor: String, chat: String, now: Long): List<JSONObject> = db.query(
        """SELECT payload FROM dm_attention_turn WHERE actor=? AND chat=? AND wake=0 AND at BETWEEN ? AND ?
            ORDER BY at DESC,rowid DESC LIMIT 8""", arrayOf<Any>(actor, chat, now - NaturalMemory.DAY, now)
    ).use { c -> buildList { while (c.moveToNext()) add(JSONObject(c.getString(0))) } }

    fun canSurface(actor: String, now: Long): Boolean = db.query(
        "SELECT 1 FROM dm_attention_seen WHERE actor=? AND surfaced>0 AND surfaced>? LIMIT 1",
        arrayOf<Any>(actor, now - NaturalMemory.PAUSE)).use { !it.moveToFirst() }

    fun recentIds(actor: String, now: Long): Set<String> = db.query(
        "SELECT uuid FROM dm_attention_seen WHERE actor=? AND seen>? LIMIT 512",
        arrayOf<Any>(actor, now - NaturalMemory.REPEAT)).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    fun page(actor: String): List<JSONObject> = db.query(
        """SELECT t.at,t.wake,t.payload,t.reply,t.chat,c.title FROM dm_attention_turn t JOIN chats c ON c.id=t.chat
           WHERE t.actor=? AND c.characterCardId=t.actor AND c.characterGroupId IS NULL
           ORDER BY t.at DESC,t.rowid DESC LIMIT 48""", arrayOf<Any>(actor)
    ).use { c -> buildList {
        while (c.moveToNext()) add(JSONObject(c.getString(2)).put("at", c.getLong(0)).put("wake", c.getInt(1) == 1)
            .put("reply", c.getString(3)).put("chat", c.getString(4)).put("window", c.getString(5)))
    } }
}
