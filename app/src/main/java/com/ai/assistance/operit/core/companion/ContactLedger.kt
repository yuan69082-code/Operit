package com.ai.assistance.operit.core.companion

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.util.AppLogger
import org.json.JSONObject

/** Contact context belongs to one assistant in one chat. Reassigning the same chat
 * changes neither the author of a private note nor the author of a past contact. */
internal object ContactLedger {
    private fun key(role: String, chat: String): String {
        require(role.isNotBlank() && chat.isNotBlank() && !role.startsWith("group:") && !role.startsWith("unassigned:"))
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        return "contact-ledger:${role.length}:$role:$chat"
    }

    private fun owns(data: JSONObject, role: String, chat: String) =
        data.opt("owner") == role && data.opt("source_chat") == chat

    private fun prepareSources(db: SupportSQLiteDatabase) {
        check(db.inTransaction())
        db.execSQL("CREATE TABLE IF NOT EXISTS local_message_authors (" +
            "message INTEGER PRIMARY KEY REFERENCES messages(messageId) ON DELETE CASCADE, " +
            "chat TEXT NOT NULL, at INTEGER NOT NULL, author TEXT NOT NULL, streaming INTEGER NOT NULL DEFAULT 0, recipient TEXT)")
        installEditTrigger(db)
    }

    // The current assignee can read visible history, but is not necessarily
    // its author. Only a host-confirmed sender at insertion supplies that fact.
    fun recordAuthor(db: SupportSQLiteDatabase, author: String, chat: String, id: Long, at: Long, streaming: Boolean = false) {
        SubjectStateBoundary.authorize(author, AssistantScope.callerId())
        prepareSources(db)
        db.execSQL("INSERT INTO local_message_authors(message,chat,at,author) VALUES(?,?,?,?)",
            arrayOf<Any>(id, chat, at, author))
        if (streaming) {
            // Earlier candidates have no stream evidence. Do not infer it from
            // old timestamps, an empty provider name, or an unfinished import.
            if (!hasField(db, "streaming"))
                db.execSQL("ALTER TABLE local_message_authors ADD COLUMN streaming INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE local_message_authors SET streaming=1 WHERE message=?", arrayOf<Any>(id))
        }
    }

    private fun installEditTrigger(db: SupportSQLiteDatabase) {
        // Editing a body can retain both its primary key and timestamp. Keep a
        // negative entry so an edited wake cannot re-use legacy trigger evidence.
        db.execSQL("CREATE TRIGGER IF NOT EXISTS detach_edited_author AFTER UPDATE OF content,sender,displayMode ON messages " +
            "WHEN NEW.content IS NOT OLD.content OR NEW.sender IS NOT OLD.sender OR NEW.displayMode IS NOT OLD.displayMode " +
            "BEGIN UPDATE local_message_authors SET author='' WHERE message=OLD.messageId; END")
    }

    fun prepareEdit(db: SupportSQLiteDatabase) {
        // The first write after an upgrade may edit a pre-existing message.
        check(db.inTransaction())
        if (db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_message_authors' " +
                "AND NOT EXISTS (SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='detach_edited_author')")
                .use { it.moveToFirst() }) installEditTrigger(db)
    }

    private fun hasField(db: SupportSQLiteDatabase, name: String): Boolean =
        db.query("PRAGMA table_info(local_message_authors)").use { rows ->
            while (rows.moveToNext()) if (rows.getString(1) == name) return@use true
            false
        }

    fun recordRecipient(db: SupportSQLiteDatabase, chat: String, id: Long, at: Long, recipient: String?) {
        prepareSources(db)
        if (!hasField(db, "recipient")) db.execSQL("ALTER TABLE local_message_authors ADD COLUMN recipient TEXT")
        db.execSQL("INSERT INTO local_message_authors(message,chat,at,author,recipient) VALUES(?,?,?,'user',?)",
            arrayOf<Any>(id, chat, at, recipient.orEmpty()))
    }

    /** A transferred or imported chat remains readable. Its membership alone
     * cannot prove who participated in a turn. The separate role clock is retained. */
    fun latestInteraction(db: SupportSQLiteDatabase, role: String, user: Boolean): Long? {
        val field = if (user) "recipient" else "author"
        if (!hasField(db, field)) return null
        val sender = if (user) "m.sender='user'" else "m.sender IN ('ai','assistant') AND m.content<>''"
        return db.query("SELECT MAX(m.timestamp) FROM messages m JOIN chats c ON c.id=m.chatId " +
            "JOIN local_message_authors a ON a.message=m.messageId AND a.chat=m.chatId AND a.at=m.timestamp " +
            "WHERE c.characterCardId=? AND COALESCE(c.characterGroupId,'')='' AND m.displayMode='NORMAL' " +
            "AND a.$field=c.characterCardId AND " + sender,
            arrayOf<Any>(role)).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
    }

    /** Only a verified live writer can carry attribution across a streaming body change. */
    fun ownsStream(db: SupportSQLiteDatabase, role: String, chat: String, id: Long, at: Long): Boolean {
        check(db.inTransaction())
        if (!hasField(db, "streaming")) return false
        return db.query("SELECT 1 FROM local_message_authors a JOIN chats c ON c.id=a.chat " +
            "JOIN messages m ON m.messageId=a.message AND m.chatId=a.chat AND m.timestamp=a.at " +
            "WHERE a.message=? AND a.chat=? AND a.at=? AND a.author=? AND a.streaming=1 AND c.characterCardId=a.author " +
            "AND COALESCE(c.characterGroupId,'')='' AND m.displayMode='NORMAL' AND m.selectedVariantIndex=0 AND m.completedAt=0",
            arrayOf<Any>(id, chat, at, role)).use { it.moveToFirst() }
    }

    fun advanceStream(db: SupportSQLiteDatabase, id: Long, role: String, streaming: Boolean) {
        check(db.inTransaction())
        db.execSQL("UPDATE local_message_authors SET author=?, streaming=? WHERE message=?",
            arrayOf<Any>(role, if (streaming) 1 else 0, id))
    }

    /** A transfer can invalidate ownership while the original collector is
     * stopping. Retire its own open marker without restoring any attribution. */
    fun closeStream(db: SupportSQLiteDatabase, id: Long, role: String, chat: String, at: Long) {
        check(db.inTransaction())
        if (!hasField(db, "streaming")) return
        db.execSQL("UPDATE local_message_authors SET streaming=0 WHERE message=? AND author=? " +
            "AND chat=? AND at=? AND streaming=1", arrayOf<Any>(id, role, chat, at))
    }

    /** Promoting a candidate replaces the version even when the text is identical. */
    fun replacedOriginal(db: SupportSQLiteDatabase, id: Long) {
        check(db.inTransaction())
        if (db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_message_authors'").use { it.moveToFirst() })
            db.execSQL("UPDATE local_message_authors SET author='' WHERE message=?", arrayOf<Any>(id))
        if (db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_chat_openings'").use { it.moveToFirst() })
            db.execSQL("DELETE FROM local_chat_openings WHERE message=?", arrayOf<Any>(id))
    }

    fun wakeMessageId(role: String, trigger: String): Long {
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest("$role:$trigger".toByteArray(Charsets.UTF_8))
        return -(java.nio.ByteBuffer.wrap(bytes).long.and(Long.MAX_VALUE).coerceAtLeast(1L))
    }

    /** Return authors for the exact hidden originals in an already loaded window.
     * Retain negative answers too, so a different known author never falls back to legacy evidence. */
    fun noteAuthors(db: SupportSQLiteDatabase, chat: String, timestamps: Map<Long, Long>): Map<Long, String> {
        if (!db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_message_authors'").use { it.moveToFirst() })
            return emptyMap()
        return buildMap {
            // Leave a bind slot for chat on SQLite builds with the 999 parameter limit.
            for (ids in timestamps.keys.chunked(998)) {
                db.query("SELECT message,at,author FROM local_message_authors WHERE chat=? AND message IN (" +
                    ids.joinToString(",") { "?" } + ")", arrayOf<Any>(chat, *ids.toTypedArray())).use { rows ->
                    while (rows.moveToNext()) {
                        val id = rows.getLong(0)
                        if (timestamps[id] == rows.getLong(1)) put(id, rows.getString(2))
                    }
                }
            }
        }
    }

    /** Use only on rows returned by the caller's existing private history query. */
    fun savedAuthor(context: Context, role: String, chat: String, id: Long, at: Long, sender: String, variantIndex: Int = 0): String {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        if (sender == "user") return "user"
        if (variantIndex != 0 || (sender != "ai" && sender != "assistant")) return "unknown"
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        if (!db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_message_authors'").use { it.moveToFirst() })
            return "unknown"
        return db.query("SELECT a.author FROM local_message_authors a JOIN chats c ON c.id=a.chat " +
            "JOIN messages m ON m.messageId=a.message AND m.chatId=a.chat AND m.timestamp=a.at " +
            "WHERE a.message=? AND a.chat=? AND a.at=? AND c.characterCardId=? AND COALESCE(c.characterGroupId,'')='' " +
            "AND a.author<>'' AND m.sender=? AND m.displayMode='NORMAL' AND m.selectedVariantIndex=0",
            arrayOf<Any>(id, chat, at, role, sender)).use { if (it.moveToFirst()) it.getString(0) else "unknown" }
    }

    /**
     * The message and its count change commit together. A user input carries no
     * text. Only the public preview already used in the ledger is retained while
     * the file is pending. No private notes or open concerns enter the chat DB.
     */
    fun recordInsert(db: SupportSQLiteDatabase, role: String, chat: String, at: Long, publicText: String?) {
        check(db.inTransaction())
        val scope = key(role, chat)
        db.execSQL("CREATE TABLE IF NOT EXISTS contact_receipts (" +
            "seq INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, token TEXT NOT NULL, at INTEGER NOT NULL, preview TEXT)")
        val token = java.util.UUID.randomUUID().toString()
        if (publicText == null) {
            db.execSQL("INSERT INTO contact_receipts(scope,token,at) VALUES(?,?,?)", arrayOf<Any>(scope, token, at))
        } else {
            db.execSQL("INSERT INTO contact_receipts(scope,token,at,preview) VALUES(?,?,?,?)",
                arrayOf<Any>(scope, token, at, publicText.take(200)))
        }
    }

    private data class Receipt(val seq: Long, val token: String, val at: Long, val preview: String?)

    private fun pending(db: SupportSQLiteDatabase, scope: String): List<Receipt> {
        if (!db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='contact_receipts'").use { it.moveToFirst() })
            return emptyList()
        return db.query("SELECT seq,token,at,preview FROM contact_receipts WHERE scope=? ORDER BY seq", arrayOf<Any>(scope)).use { rows ->
            buildList {
                while (rows.moveToNext()) add(Receipt(rows.getLong(0), rows.getString(1), rows.getLong(2),
                    if (rows.isNull(3)) null else rows.getString(3)))
            }
        }
    }

    private fun project(data: JSONObject, role: String, chat: String, receipts: List<Receipt>) {
        check(data.length() == 0 || owns(data, role, chat)) { "联系记录与助手或会话不符" }
        // A process may stop after the atomic file replacement but before deleting
        // the acknowledged prefix. A token names that exact prefix across restarts.
        val ack = data.optString("applied_receipt")
        val first = receipts.indexOfLast { it.token == ack } + 1
        for (index in first until receipts.size) {
            val receipt = receipts[index]
            if (receipt.preview == null) {
                if (data.length() == 0) continue
                applyUser(data, receipt.at)
            } else {
                data.put("owner", role).put("source_chat", chat)
                    .put("last_contact_at", receipt.at).put("last_contact_text", receipt.preview)
                    .put("unanswered", data.optInt("unanswered") + 1).put("quiet_streak", 0)
            }
            data.put("applied_receipt", receipt.token)
        }
    }

    fun read(context: Context, role: String?, chat: String): JSONObject {
        if (role.isNullOrBlank() || chat.isBlank() || role.startsWith("group:") || role.startsWith("unassigned:")) return JSONObject()
        val scope = key(role, chat)
        val store = CompanionStore(context)
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        return store.syncLocked(scope) {
            store.read(scope).also { project(it, role, chat, pending(db, scope)) }
        }
    }

    fun update(context: Context, role: String, chat: String, change: (JSONObject) -> Unit): JSONObject =
        persist(context, role, chat, change)

    // Never take a companion file lock inside the Room transaction. A failed
    // auxiliary write must neither resend the message nor hide its receipt.
    fun committed(context: Context, role: String, chat: String) {
        try {
            persist(context, role, chat, null)
        } catch (failure: Exception) {
            AppLogger.e("ContactLedger", "消息和联系回执已保存，联系账尚未写入", failure)
        }
    }

    private fun persist(context: Context, role: String, chat: String, change: ((JSONObject) -> Unit)?): JSONObject {
        val scope = key(role, chat)
        val store = CompanionStore(context)
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        return store.syncLocked(scope) {
            val receipts = pending(db, scope)
            if (change == null && receipts.isEmpty()) return@syncLocked JSONObject()
            val result = if (change == null && receipts.none { it.preview != null } && store.read(scope).length() == 0) {
                JSONObject() // An ordinary conversation need not create a contact file.
            } else store.update(scope) { data ->
                project(data, role, chat, receipts)
                if (data.length() == 0) data.put("owner", role).put("source_chat", chat)
                change?.invoke(data)
                check(owns(data, role, chat)) { "联系记录的归属不能改变" }
            }
            receipts.lastOrNull()?.let {
                db.execSQL("DELETE FROM contact_receipts WHERE scope=? AND seq<=?", arrayOf<Any>(scope, it.seq))
            }
            result
        }
    }

    private fun applyUser(data: JSONObject, at: Long) {
        if (at > data.optLong("last_user_at") && at >= data.optLong("last_contact_at")) {
            data.put("last_user_at", at).put("unanswered", 0).put("quiet_streak", 0)
        }
    }

    /** Older files cannot prove authorship. Keep them intact and separately inspectable
     * by the user. Never introduce their contents into another assistant's prompt. */
    fun legacyForUser(context: Context, chat: String): JSONObject {
        check(AssistantScope.callerId() == null)
        return CompanionStore(context).read("ledger:$chat")
    }
}
