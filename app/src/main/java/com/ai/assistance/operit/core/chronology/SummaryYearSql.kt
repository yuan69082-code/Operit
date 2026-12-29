package com.ai.assistance.operit.core.chronology

import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import org.json.JSONObject
import java.security.MessageDigest

/** Run under the same Room database transaction as the message write. */
internal class SummaryYearSql(private val db: SupportSQLiteDatabase) {
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    fun install() {
        db.execSQL("CREATE TABLE IF NOT EXISTS year_summary_v(id INTEGER PRIMARY KEY, rev INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS year_summary_ops(op TEXT PRIMARY KEY, owner TEXT NOT NULL, id INTEGER NOT NULL, rev TEXT NOT NULL)")
        // Persist across delete/reinsert of a legacy id and changes back to identical text.
        for (action in listOf("UPDATE", "DELETE")) {
            db.execSQL("CREATE TRIGGER IF NOT EXISTS year_summary_$action AFTER $action ON messages " +
                "WHEN OLD.sender='summary' BEGIN " +
                "UPDATE year_summary_v SET rev=rev+1 WHERE id=OLD.messageId; " +
                "INSERT INTO year_summary_v(id,rev) SELECT OLD.messageId,1 " +
                "WHERE NOT EXISTS(SELECT 1 FROM year_summary_v WHERE id=OLD.messageId); END")
        }
    }

    class Row(val id: Long, val chat: String, val at: Long, val snapshot: Snapshot)

    // A millisecond identity with siblings or alternate versions cannot be edited
    // safely as a single summary. Keep those groups and all source messages intact.
    fun rows(owner: String, id: Long? = null): List<Row> {
        val select = """SELECT m.messageId,m.chatId,m.timestamp,m.content,COALESCE(v.rev,0)
            FROM messages m JOIN chats c ON c.id=m.chatId
            LEFT JOIN year_summary_v v ON v.id=m.messageId
            WHERE c.characterCardId=? AND COALESCE(c.characterGroupId,'')='' AND c.locked=0
              AND m.sender='summary' AND m.displayMode='NORMAL' AND m.selectedVariantIndex=0
              AND NOT EXISTS(SELECT 1 FROM messages x WHERE x.chatId=m.chatId AND
                  x.timestamp=m.timestamp AND x.messageId<>m.messageId)
              AND NOT EXISTS(SELECT 1 FROM message_variants a WHERE a.chatId=m.chatId AND
                  a.messageTimestamp=m.timestamp)"""
        val args = if (id == null) arrayOf<Any>(owner) else arrayOf<Any>(owner, id)
        return db.query(select + (if (id == null) "" else " AND m.messageId=?"), args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val chat = cursor.getString(1)
                    val at = cursor.getLong(2)
                    val version = hash(chat) + ":" + at + ":" + cursor.getLong(4)
                    add(Row(cursor.getLong(0), chat, at, Snapshot(version, cursor.getString(3))))
                }
            }
        }
    }

    private fun scalar(sql: String, vararg args: Any): Long? = db.query(sql, args).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
    }

    private fun marker(chat: String, at: Long, body: String): Long? {
        if (scalar("SELECT 1 FROM sqlite_master WHERE type='table' AND name='dm_summary'") == null) return null
        return scalar("SELECT source_start FROM dm_summary WHERE chat=? AND at=? AND digest=?", chat, at, hash(body))
    }

    private fun retain(chat: String, at: Long, start: Long, body: String) {
        db.execSQL("INSERT OR REPLACE INTO dm_summary(chat,at,source_start,digest) VALUES(?,?,?,?)",
            arrayOf<Any>(chat, at, start, hash(body)))
    }

    /** Capture only an existing exact marker. The standard invalidate trigger still
     * runs. Reattach after a proven date-only change to the very same summary. */
    fun synced(old: JSONObject?, next: JSONObject): (() -> Unit)? {
        if (old == null || old.optString("sender") != "summary" || old.has("duplicates") || next.has("duplicates")) return null
        val keys = old.keys().asSequence().toSet() + next.keys().asSequence().toSet()
        if (keys.any { it != "content" && old.opt(it)?.toString() != next.opt(it)?.toString() }) return null
        val before = old.getString("content")
        val body = next.getString("content")
        if (before == body) return null
        val chat = old.getString("chatId")
        val at = old.getLong("timestamp")
        val start = marker(chat, at, before) ?: return null
        if (!CalendarYears.addition(before, body) && !CalendarYears.addition(body, before)) return null
        return { retain(chat, at, start, body) }
    }

    fun revise(owner: String, id: Long, expected: Snapshot, body: String, op: String): String? {
        check(db.inTransaction())
        db.query("SELECT rev FROM year_summary_ops WHERE op=? AND owner=? AND id=?", arrayOf<Any>(op, owner, id)).use {
            if (it.moveToFirst()) return it.getString(0)
        }
        val row = rows(owner, id).singleOrNull() ?: return null
        if (row.snapshot != expected) return null
        require(CalendarYears.addition(expected.text, body) || CalendarYears.addition(body, expected.text))
        val start = marker(row.chat, row.at, expected.text)
        db.compileStatement("UPDATE messages SET content=? WHERE messageId=? AND chatId=? AND timestamp=? AND sender='summary' AND content=?").use {
            it.bindString(1, body)
            it.bindLong(2, id)
            it.bindString(3, row.chat)
            it.bindLong(4, row.at)
            it.bindString(5, expected.text)
            check(it.executeUpdateDelete() == 1)
        }
        if (start != null) retain(row.chat, row.at, start, body)
        val updated = rows(owner, id).single().snapshot
        check(updated.version != expected.version && updated.text == body)
        db.execSQL("INSERT INTO year_summary_ops(op,owner,id,rev) VALUES(?,?,?,?)", arrayOf<Any>(op, owner, id, updated.version))
        return updated.version
    }
}
