package com.ai.assistance.operit.core.memory

import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Read receipts only. The daily protocol owns revisions, generation of pending reviews and all jobs. */
internal class MemoryReplica(context: Context, private val role: String) {
    private val db by lazy { AppDatabase.getDatabase(context).openHelper.writableDatabase }
    companion object {
        val changes = AtomicLong()
        val reviewChanges = AtomicLong()
        private val turnOrder = compareByDescending<JSONObject> { it.getLong("at") }
            .thenBy { it.getString("chat") }.thenBy { it.getString("frame") }
        private val seenOrder = compareByDescending<JSONObject> { it.getLong("surfaced") }
            .thenByDescending { it.getLong("seen") }.thenBy { it.getString("uuid") }

        // Same limits as MemoryTurnLedger. Neither an older callback nor an offline phone
        // can erase a delivered reply or move a natural resurfacing timestamp backwards.
        fun combine(a: JSONObject, b: JSONObject): JSONObject {
            fun entries(key: String) = a.getJSONArray(key).memoryRows() + b.getJSONArray(key).memoryRows()
            val turns = entries("turns").groupBy { it.getString("chat") to it.getString("frame") }.values.map { rows ->
                rows.maxWith(compareBy<JSONObject> { it.getString("reply").isNotBlank() }
                    .thenBy { it.getJSONObject("payload").getJSONArray("rows").length() }
                    .thenBy { it.toString() })
            }.sortedWith(turnOrder).take(48)
            val cutoff = (turns.firstOrNull()?.getLong("at") ?: 0L) - NaturalMemory.REPEAT
            val seen = entries("seen").groupBy { it.getString("uuid") }.map { (uuid, rows) ->
                JSONObject().put("uuid", uuid).put("seen", rows.maxOf { it.getLong("seen") })
                    .put("surfaced", rows.maxOf { it.getLong("surfaced") })
            }.filter { it.getLong("seen") >= cutoff }.sortedWith(seenOrder).take(512)
            return JSONObject().put("turns", JSONArray(turns)).put("seen", JSONArray(seen))
        }
    }

    fun reviewedKeys(): List<String> = db.query(
        "SELECT id FROM dm_revision_review WHERE actor=? AND state='reviewed' ORDER BY rowid", arrayOf<Any>(role)
    ).use { c -> buildList { while (c.moveToNext()) add("review:" + c.getString(0)) } }

    fun review(id: String): JSONObject? = db.query(
        "SELECT uuid,version,refs,links,result FROM dm_revision_review WHERE actor=? AND id=? AND state='reviewed'",
        arrayOf<Any>(role, id)
    ).use { c ->
        if (!c.moveToFirst()) null else JSONObject().put("uuid", c.getString(0)).put("version", c.getInt(1))
            .put("refs", JSONArray(c.getString(2))).put("links", JSONArray(c.getString(3))).put("result", JSONObject(c.getString(4)))
    }

    fun receiveReview(id: String, expected: String?, row: JSONObject) = DailyMemoryStore(db).transaction {
        check(review(id)?.toString() == expected) { "companion_changed_locally" }
        val uuid = row.getString("uuid")
        val version = row.getInt("version")
        val refs = row.getJSONArray("refs")
        val links = row.getJSONArray("links")
        val result = row.getJSONObject("result")
        require(uuid.isNotBlank() && version >= 2 && id == "$uuid:$version" && result.getInt("memory_version") >= version)
        require(refs.length() <= 16 && links.length() <= 16 && result.getString("reason").isNotBlank())
        // Can arrive before dm_record. The original get() still checks publication, and
        // DailyMemoryRevisionReview.enqueue uses INSERT OR IGNORE on the same revision.
        db.execSQL("""INSERT OR REPLACE INTO dm_revision_review(actor,id,uuid,version,refs,links,state,result)
            VALUES(?,?,?,?,?,?,'reviewed',?)""", arrayOf<Any>(role,id,uuid,version,refs.toString(),links.toString(),result.toString()))
    }

    fun attention(): JSONObject? {
        val turns = db.query("""SELECT t.chat,t.frame,t.at,t.wake,t.payload,t.reply FROM dm_attention_turn t
            LEFT JOIN chats c ON c.id=t.chat WHERE t.actor=? AND (c.id IS NULL OR
            (c.characterCardId=t.actor AND c.characterGroupId IS NULL)) ORDER BY t.at DESC,t.chat,t.frame LIMIT 48""",
            arrayOf<Any>(role)).use { c -> JSONArray().apply {
            while (c.moveToNext()) put(JSONObject().put("chat",c.getString(0)).put("frame",c.getString(1))
                .put("at",c.getLong(2)).put("wake",c.getInt(3)).put("payload",JSONObject(c.getString(4))).put("reply",c.getString(5)))
        } }
        val seen = db.query("""SELECT uuid,seen,surfaced FROM dm_attention_seen WHERE actor=?
            ORDER BY surfaced DESC,seen DESC,uuid LIMIT 512""", arrayOf<Any>(role)).use { c -> JSONArray().apply {
            while (c.moveToNext()) put(JSONObject().put("uuid",c.getString(0)).put("seen",c.getLong(1)).put("surfaced",c.getLong(2)))
        } }
        if (turns.length() == 0 && seen.length() == 0) return null
        return JSONObject().put("turns", turns).put("seen", seen)
    }

    fun receiveAttention(expected: String?, row: JSONObject) = DailyMemoryStore(db).transaction {
        val local = attention()
        check(local?.toString() == expected) { "companion_changed_locally" }
        require(row.getJSONArray("turns").length() <= 48 && row.getJSONArray("seen").length() <= 512)
        val merged = if (local == null) row else combine(local, row)
        val turns = merged.getJSONArray("turns").memoryRows()
        val seen = merged.getJSONArray("seen").memoryRows()
        // Usually just one turn and one or two timestamps changed. Keep existing rowids
        // for same-time tie breaks, and never touch another role or a hidden group row.
        fun turnKey(turn: JSONObject) = turn.getString("chat") to turn.getString("frame")
        val oldTurns = local?.getJSONArray("turns")?.memoryRows().orEmpty().associateBy(::turnKey)
        val oldSeen = local?.getJSONArray("seen")?.memoryRows().orEmpty().associateBy { it.getString("uuid") }
        for ((chat,frame) in oldTurns.keys - turns.map(::turnKey).toSet())
            db.execSQL("DELETE FROM dm_attention_turn WHERE actor=? AND chat=? AND frame=?",arrayOf<Any>(role,chat,frame))
        for (uuid in oldSeen.keys - seen.map { it.getString("uuid") }.toSet())
            db.execSQL("DELETE FROM dm_attention_seen WHERE actor=? AND uuid=?",arrayOf<Any>(role,uuid))
        for (t in turns.asReversed()) {
            if (oldTurns[turnKey(t)]?.toString() == t.toString()) continue
            val chat = t.getString("chat")
            require(chat.isNotBlank() && t.getString("frame").isNotBlank() && t.getInt("wake") in 0..1)
            // Chat sync is independent. The UI requires the private window to exist and match this actor.
            db.execSQL("""INSERT OR REPLACE INTO dm_attention_turn(actor,chat,frame,at,wake,payload,reply)
                SELECT ?,?,?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM chats WHERE id=? AND
                (characterCardId IS NOT ? OR characterGroupId IS NOT NULL))""",
                arrayOf<Any>(role,chat,t.getString("frame"),t.getLong("at"),t.getInt("wake"),
                    t.getJSONObject("payload").toString(),t.getString("reply"),chat,role))
        }
        for (s in seen) {
            if (oldSeen[s.getString("uuid")]?.toString() == s.toString()) continue
            db.execSQL("INSERT OR REPLACE INTO dm_attention_seen(actor,uuid,seen,surfaced) VALUES(?,?,?,?)",
                arrayOf<Any>(role,s.getString("uuid"),s.getLong("seen"),s.getLong("surfaced")))
        }
    }.also { changes.incrementAndGet() }
}
