package com.ai.assistance.operit.data.sync

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.chronology.CalendarYears
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.Writer

/** Extra sync tables share the chat DB transaction; existing Room entities remain unchanged. */
internal class CloudSyncStore(private val db: SupportSQLiteDatabase) {
    data class Pending(val operation: JSONObject, val generation: Long, val wireReady: Boolean = false)
    data class Conflict(val kind: String, val key: String, val local: String, val remote: String)

    companion object {
        /** Capture remains installed while transport is paused. Repair on database open,
         * before any Room writer can reach a trigger left by an older app version. */
        fun repairInstalledSchema(db: SupportSQLiteDatabase) {
            val installed = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='cloud_sync_state'").use { it.moveToFirst() }
            if (installed) CloudSyncStore(db).install()
        }

        val fields = mapOf(
            "chat" to listOf("id", "title", "createdAt", "updatedAt", "parentChatId", "locked", "pinned"),
            "message" to listOf("chatId", "sender", "content", "timestamp", "orderIndex", "roleName", "selectedVariantIndex",
                "provider", "modelName", "inputTokens", "outputTokens", "cachedInputTokens", "sentAt", "outputDurationMs",
                "waitDurationMs", "completedAt", "displayMode", "isFavorite"),
            "variant" to listOf("chatId", "messageTimestamp", "variantIndex", "content", "roleName", "provider", "modelName",
                "inputTokens", "outputTokens", "cachedInputTokens", "sentAt", "outputDurationMs", "waitDurationMs", "completedAt")
        )
        private val tables = mapOf("chat" to "chats", "message" to "messages", "variant" to "message_variants")
        private fun keySql(kind: String, prefix: String) = when (kind) {
            "chat" -> "${prefix}id"
            "message" -> "${prefix}chatId || ':' || ${prefix}timestamp"
            "variant" -> "${prefix}chatId || ':' || ${prefix}messageTimestamp || ':' || ${prefix}variantIndex"
            else -> error("Unknown record kind")
        }
        private fun row(cursor: Cursor): JSONObject = JSONObject().apply {
            cursor.columnNames.forEachIndexed { i, name -> put(name, when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                else -> cursor.getString(i)
            }) }
        }
    }

    fun <T> transaction(action: () -> T): T {
        db.beginTransaction()
        try { val result = action(); db.setTransactionSuccessful(); return result }
        finally { db.endTransaction() }
    }

    fun install() = transaction {
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_sync_state (id INTEGER PRIMARY KEY CHECK(id=1), role TEXT NOT NULL, subject TEXT NOT NULL, device TEXT NOT NULL, enabled INTEGER NOT NULL, applying INTEGER NOT NULL, cursor INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_sync_dirty (kind TEXT NOT NULL, key TEXT NOT NULL, generation INTEGER NOT NULL, mode TEXT NOT NULL, PRIMARY KEY(kind,key))")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_sync_versions (kind TEXT NOT NULL, key TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(kind,key))")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_sync_outbox (kind TEXT NOT NULL, key TEXT NOT NULL, generation INTEGER NOT NULL, operation TEXT NOT NULL, wire_ready INTEGER NOT NULL, PRIMARY KEY(kind,key))")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_sync_conflicts (kind TEXT NOT NULL, key TEXT NOT NULL, local TEXT NOT NULL, remote TEXT NOT NULL, PRIMARY KEY(kind,key))")
        // Archive conflicting first-import copies even after selecting the cloud baseline.
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_sync_archive (id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, key TEXT NOT NULL, payload TEXT NOT NULL, created INTEGER NOT NULL)")
        for ((kind, table) in tables) {
            for (event in listOf("INSERT", "UPDATE", "DELETE")) {
                val prefix = if (event == "DELETE") "OLD." else "NEW."
                val belongs = if (kind == "chat") "${prefix}characterCardId=(SELECT role FROM cloud_sync_state WHERE id=1) AND ${prefix}characterGroupId IS NULL"
                    else "EXISTS(SELECT 1 FROM chats c WHERE c.id=${prefix}chatId AND c.characterCardId=(SELECT role FROM cloud_sync_state WHERE id=1) AND c.characterGroupId IS NULL)"
                val changed = if (event == "UPDATE") {
                    val columns = if (kind == "chat") fields.getValue(kind) - "updatedAt" else fields.getValue(kind)
                    " AND (" + columns.joinToString(" OR ") { "OLD.`$it` IS NOT NEW.`$it`" } + ")"
                } else ""
                val k = keySql(kind, prefix)
                val trigger = "cloud_sync_${kind}_${event.lowercase()}"
                // Room @Update emits UPDATE OR ABORT. SQLite applies that outer conflict
                // policy to trigger INSERT OR REPLACE too, aborting the chat write when
                // its dirty key already exists. Update/insert disjoint rows instead.
                // Replace persisted definitions atomically; IF NOT EXISTS retains the bug.
                db.execSQL("DROP TRIGGER IF EXISTS $trigger")
                db.execSQL("""CREATE TRIGGER $trigger AFTER $event ON $table
                    WHEN (SELECT enabled=1 AND applying=0 FROM cloud_sync_state WHERE id=1) AND ($belongs)$changed
                    BEGIN
                        UPDATE cloud_sync_dirty SET generation=generation+1 WHERE kind='$kind' AND key=$k;
                        INSERT INTO cloud_sync_dirty(kind,key,generation,mode)
                        SELECT '$kind', $k, 1, 'edit'
                        WHERE NOT EXISTS(SELECT 1 FROM cloud_sync_dirty WHERE kind='$kind' AND key=$k);
                    END""".trimIndent())
            }
        }
    }

    fun binding(): JSONObject? = db.query("SELECT * FROM cloud_sync_state WHERE id=1").use { if (it.moveToFirst()) row(it) else null }

    fun bind(role: String, subject: String, device: String, replaceDevice: Boolean = false) = transaction {
        val old = binding()
        if (old != null) {
            require(old.getString("role") == role && old.getString("subject") == subject && (replaceDevice || old.getString("device") == device)) {
                "Existing sync binding must be retained; use its original connection settings"
            }
            db.execSQL("UPDATE cloud_sync_state SET enabled=1,device=? WHERE id=1", arrayOf(device))
        } else {
            // The INSERT SELECTs and triggers start atomically, including existing new-phone history.
            db.execSQL("INSERT INTO cloud_sync_state VALUES(1,?,?,?,1,0,0)", arrayOf(role, subject, device))
            for ((kind, table) in tables) {
                val where = if (kind == "chat") "characterCardId=? AND characterGroupId IS NULL"
                    else "chatId IN (SELECT id FROM chats WHERE characterCardId=? AND characterGroupId IS NULL)"
                db.execSQL("INSERT INTO cloud_sync_dirty SELECT '$kind',${keySql(kind, "")},1,'seed' FROM $table WHERE $where GROUP BY ${keySql(kind, "")}", arrayOf(role))
            }
        }
    }

    fun cursor(): Long = binding()?.getLong("cursor") ?: 0L
    fun pendingCount() = db.query("SELECT COUNT(*) FROM cloud_sync_dirty").use { it.moveToFirst(); it.getInt(0) }
    fun conflicts(): List<Conflict> = db.query("SELECT * FROM cloud_sync_conflicts LIMIT 50").use { c ->
        buildList { while (c.moveToNext()) add(Conflict(c.getString(0), c.getString(1), c.getString(2), c.getString(3))) }
    }

    fun exportArchive(writer: Writer) {
        db.query("SELECT kind,key,payload,created FROM cloud_sync_archive ORDER BY id").use { c ->
            while (c.moveToNext()) {
                writer.write(row(c).toString()); writer.write("\n")
            }
        }
    }

    private fun local(kind: String, id: String): JSONObject? {
        val columns = fields.getValue(kind).joinToString(",") { "`$it`" }
        val order = if (kind == "message") " ORDER BY messageId" else ""
        return db.query("SELECT $columns FROM ${tables.getValue(kind)} WHERE ${keySql(kind, "")}=?$order", arrayOf(id)).use {
            if (!it.moveToFirst()) null else row(it).also { first ->
                val duplicates = JSONArray()
                while (it.moveToNext()) {
                    if (kind != "message") throw SyncDataError("nonunique_${kind}_identity")
                    duplicates.put(row(it))
                }
                // Legacy history may contain several genuine messages in the same millisecond.
                // Preserve every row; changing its timestamp would break existing references.
                if (duplicates.length() > 0) first.put("duplicates", duplicates)
            }
        }
    }

    private fun revision(kind: String, key: String): Long = db.query("SELECT revision FROM cloud_sync_versions WHERE kind=? AND key=?", arrayOf(kind, key)).use {
        if (it.moveToFirst()) it.getLong(0) else 0L
    }
    private fun generation(kind: String, key: String): Long? = db.query("SELECT generation FROM cloud_sync_dirty WHERE kind=? AND key=?", arrayOf(kind, key)).use {
        if (it.moveToFirst()) it.getLong(0) else null
    }
    private fun blocked(kind: String, key: String) = db.query("SELECT 1 FROM cloud_sync_conflicts WHERE kind=? AND key=?", arrayOf(kind, key)).use { it.moveToFirst() }

    fun prepare(): Pending? = transaction {
        db.query("SELECT operation,generation,wire_ready FROM cloud_sync_outbox LIMIT 1").use {
            if (it.moveToFirst()) return@transaction Pending(JSONObject(it.getString(0)), it.getLong(1), it.getInt(2) == 1)
        }
        db.query("""SELECT d.* FROM cloud_sync_dirty d WHERE NOT EXISTS
            (SELECT 1 FROM cloud_sync_conflicts c WHERE c.kind=d.kind AND c.key=d.key)
            ORDER BY CASE d.kind WHEN 'chat' THEN 0 WHEN 'message' THEN 1 ELSE 2 END, d.key LIMIT 1""").use {
            if (!it.moveToFirst()) return@transaction null
            val kind = it.getString(0); val key = it.getString(1); val gen = it.getLong(2)
            val payload = local(kind, key)
            val mode = if (payload == null) "edit" else it.getString(3)
            val op = JSONObject().put("id", UUID.randomUUID().toString()).put("kind", kind).put("key", key)
                .put("base", revision(kind, key)).put("mode", mode).put("payload", payload ?: JSONObject.NULL)
            db.execSQL("INSERT INTO cloud_sync_outbox VALUES(?,?,?,?,0)", arrayOf(kind, key, gen, op.toString()))
            Pending(op, gen)
        }
    }

    fun prepareWire(pending: Pending, wire: JSONObject): Pending = transaction {
        require(pending.operation.getString("id") == wire.getString("id"))
        db.execSQL("UPDATE cloud_sync_outbox SET operation=?,wire_ready=1 WHERE kind=? AND key=? AND generation=?", arrayOf(
            wire.toString(), wire.getString("kind"), wire.getString("key"), pending.generation))
        Pending(wire, pending.generation, true)
    }

    private fun archive(kind: String, key: String, payload: Any) {
        db.execSQL("INSERT INTO cloud_sync_archive(kind,key,payload,created) VALUES(?,?,?,?)", arrayOf(kind, key, payload.toString(), System.currentTimeMillis()))
    }
    private fun conflict(kind: String, key: String, remote: JSONObject) {
        val current = local(kind, key) ?: JSONObject.NULL
        // Prior unresolved local copies remain available when new remote revisions arrive.
        archive(kind, key, current)
        db.execSQL("INSERT OR REPLACE INTO cloud_sync_conflicts VALUES(?,?,?,?)", arrayOf(kind, key, current.toString(), remote.toString()))
    }

    /** Return affected chat IDs for display refresh; no model or memory hooks are invoked. */
    fun acknowledge(pending: Pending, response: JSONObject): Set<String> = transaction {
        val op = pending.operation; val kind = op.getString("kind"); val key = op.getString("key")
        require(response.getString("id") == op.getString("id"))
        val remote = response.getJSONObject("record")
        require(remote.getString("kind") == kind && remote.getString("key") == key)
        val status = response.getString("status")
        val unchanged = generation(kind, key) == pending.generation
        var affected = emptySet<String>()
        when (status) {
            "applied", "existing" -> {
                setRevision(remote)
                if (unchanged) db.execSQL("DELETE FROM cloud_sync_dirty WHERE kind=? AND key=?", arrayOf(kind, key))
                else db.execSQL("UPDATE cloud_sync_dirty SET mode='edit' WHERE kind=? AND key=?", arrayOf(kind, key))
            }
            "seed_conflict" -> {
                archive(kind, key, op.get("payload"))
                if (unchanged) {
                    affected = apply(remote)
                    if (!blocked(kind, key)) db.execSQL("DELETE FROM cloud_sync_dirty WHERE kind=? AND key=?", arrayOf(kind, key))
                } else conflict(kind, key, remote)
            }
            "conflict", "parent_missing" -> conflict(kind, key, remote)
            else -> throw SyncDataError("unsupported_acknowledgement")
        }
        db.execSQL("DELETE FROM cloud_sync_outbox WHERE kind=? AND key=?", arrayOf(kind, key))
        affected
    }

    fun receive(page: JSONObject): Set<String> = transaction {
        val records = page.getJSONArray("records")
        val affected = mutableSetOf<String>()
        var last = cursor()
        for (i in 0 until records.length()) {
            val remote = records.getJSONObject(i)
            val next = remote.getLong("revision")
            require(next > last); last = next
            val kind = remote.getString("kind"); val key = remote.getString("key")
            require(kind in fields)
            if (next <= revision(kind, key)) continue
            val pendingChildren = kind in listOf("chat", "message") && remote.isNull("payload") && db.query(
                "SELECT 1 FROM cloud_sync_dirty WHERE " + (if (kind == "chat") "kind!='chat'" else "kind='variant'") +
                    " AND substr(key,1,?)=? LIMIT 1", arrayOf(key.length + 1, "$key:")).use { it.moveToFirst() }
            if (generation(kind, key) != null || blocked(kind, key) || pendingChildren) conflict(kind, key, remote)
            else affected.addAll(apply(remote))
        }
        require(page.getLong("cursor") == last)
        db.execSQL("UPDATE cloud_sync_state SET cursor=? WHERE id=1", arrayOf(last))
        affected
    }

    fun resolve(kind: String, key: String, useLocal: Boolean): Set<String> = transaction {
        val remote = db.query("SELECT remote FROM cloud_sync_conflicts WHERE kind=? AND key=?", arrayOf(kind, key)).use {
            check(it.moveToFirst()); JSONObject(it.getString(0))
        }
        archive(kind, key, local(kind, key) ?: JSONObject.NULL)
        val affected = if (useLocal) {
            setRevision(remote)
            db.execSQL("INSERT OR REPLACE INTO cloud_sync_dirty VALUES(?,?,?,'edit')", arrayOf(kind, key, (generation(kind, key) ?: 0L) + 1L))
            emptySet()
        } else {
            val changed = apply(remote, acceptYearRemoval = true)
            db.execSQL("DELETE FROM cloud_sync_dirty WHERE kind=? AND key=?", arrayOf(kind, key))
            changed
        }
        db.execSQL("DELETE FROM cloud_sync_outbox WHERE kind=? AND key=?", arrayOf(kind, key))
        db.execSQL("DELETE FROM cloud_sync_conflicts WHERE kind=? AND key=?", arrayOf(kind, key))
        affected
    }

    private fun setRevision(remote: JSONObject) {
        db.execSQL("INSERT OR REPLACE INTO cloud_sync_versions VALUES(?,?,?)", arrayOf(remote.getString("kind"), remote.getString("key"), remote.getLong("revision")))
    }

    private class SummaryChange(val removesYear: Boolean, val restoreSource: (() -> Unit)? = null)

    /** Only the same single, non-variant summary and an exact calendar-only
     * replacement can carry a source marker through dm_summary_changed. */
    private fun summaryChange(old: JSONObject?, next: JSONObject?): SummaryChange? {
        if (old == null || next == null || old.optString("sender") != "summary" ||
            old.has("duplicates") || next.has("duplicates") || old.optString("displayMode") != "NORMAL" ||
            old.optInt("selectedVariantIndex", -1) != 0) return null
        if (old.length() != next.length() || old.keys().asSequence().any {
                it != "content" && (!next.has(it) || old.opt(it)?.toString() != next.opt(it)?.toString())
            }) return null
        val before = old.opt("content") as? String ?: return null
        val after = next.opt("content") as? String ?: return null
        if (before == after) return null
        val removal = CalendarYears.addition(after, before)
        if (!removal && !CalendarYears.addition(before, after)) return null
        val chat = old.getString("chatId")
        val at = old.getLong("timestamp")
        val owned = db.query("""SELECT 1 FROM chats c JOIN cloud_sync_state s ON c.characterCardId=s.role
            WHERE s.id=1 AND c.id=? AND c.characterGroupId IS NULL""", arrayOf<Any>(chat)).use { it.moveToFirst() }
        require(owned) { "Summary belongs to another chat owner" }
        if (db.query("SELECT 1 FROM message_variants WHERE chatId=? AND messageTimestamp=?",
                arrayOf<Any>(chat, at)).use { it.moveToFirst() }) return null
        val hasMarkers = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='dm_summary'").use { it.moveToFirst() }
        if (!hasMarkers) return SummaryChange(removal)
        val start = db.query("SELECT source_start FROM dm_summary WHERE chat=? AND at=? AND digest=?",
            arrayOf<Any>(chat, at, signature(before))).use { if (it.moveToFirst()) it.getLong(0) else null }
            ?: return SummaryChange(removal)
        return SummaryChange(removal) {
            db.execSQL("INSERT OR REPLACE INTO dm_summary(chat,at,source_start,digest) VALUES(?,?,?,?)",
                arrayOf<Any>(chat, at, start, signature(after)))
        }
    }

    private fun apply(remote: JSONObject, acceptYearRemoval: Boolean = false): Set<String> {
        val kind = remote.getString("kind"); val key = remote.getString("key")
        val old = local(kind, key)
        val payload = if (remote.isNull("payload")) null else remote.getJSONObject("payload")
        if (payload != null) {
            val expected = when (kind) {
                "chat" -> payload.getString("id")
                "message" -> payload.getString("chatId") + ":" + payload.getLong("timestamp")
                "variant" -> payload.getString("chatId") + ":" + payload.getLong("messageTimestamp") + ":" + payload.getInt("variantIndex")
                else -> error("Unsupported record")
            }
            require(key == expected) { "Record identity mismatch" }
        }
        val year = if (kind == "message") summaryChange(old, payload) else null
        if (year?.removesYear == true && !acceptYearRemoval) {
            // The old wire format cannot distinguish an undo from a restored
            // stale replica. Keep both versions for the existing conflict picker.
            conflict(kind, key, remote)
            return emptySet()
        }
        val chatId = if (kind == "chat") key else (payload ?: old)?.getString("chatId")
        db.execSQL("UPDATE cloud_sync_state SET applying=1 WHERE id=1")
        try {
            if (payload == null) {
                if (kind == "chat") {
                    // Choosing a remote chat deletion must not destroy recoverable local-only children.
                    for (childKind in listOf("message", "variant")) {
                        val columns = fields.getValue(childKind).joinToString(",") { "`$it`" }
                        db.query("SELECT $columns FROM ${tables.getValue(childKind)} WHERE chatId=?", arrayOf(key)).use { c ->
                            while (c.moveToNext()) {
                                val saved = row(c)
                                val childKey = key + ":" + saved.getLong(if (childKind == "message") "timestamp" else "messageTimestamp") +
                                    if (childKind == "variant") ":" + saved.getInt("variantIndex") else ""
                                archive(childKind, childKey, saved)
                            }
                        }
                    }
                }
                db.delete(tables.getValue(kind), "${keySql(kind, "") }=?", arrayOf(key))
            } else {
                val rows = if (kind == "message") messageRows(payload) else listOf(payload)
                val values = recordValues(kind, rows.first())
                if (kind == "chat") {
                    val state = requireNotNull(binding())
                    // Bind to this phone's explicit assistant; IDs/names on another phone are not authority.
                    db.query("SELECT characterCardId FROM chats WHERE id=?", arrayOf(key)).use {
                        require(!it.moveToFirst() || it.getString(0) == state.getString("role")) { "Chat belongs to another local assistant" }
                    }
                    values.put("characterCardId", state.getString("role"))
                    if (old == null) {
                        values.put("inputTokens", 0L); values.put("outputTokens", 0L); values.put("currentWindowSize", 0L)
                        values.put("displayOrder", -payload.getLong("createdAt"))
                    }
                }
                if (kind == "message") {
                    val ids = db.query("SELECT messageId FROM messages WHERE ${keySql(kind, "")}=? ORDER BY messageId", arrayOf(key)).use { c ->
                        buildList { while (c.moveToNext()) add(c.getLong(0)) }
                    }
                    // Update existing row IDs in place, including all sibling messages.
                    // A remote group shrinking is an explicit synchronized deletion, not deduplication.
                    rows.forEachIndexed { index, item ->
                        val itemValues = recordValues(kind, item)
                        if (index < ids.size) db.update("messages", SQLiteDatabase.CONFLICT_ABORT, itemValues, "messageId=?", arrayOf(ids[index]))
                        else db.insert("messages", SQLiteDatabase.CONFLICT_ABORT, itemValues)
                    }
                    ids.drop(rows.size).forEach { db.delete("messages", "messageId=?", arrayOf(it)) }
                    year?.restoreSource?.invoke()
                } else if (old != null) {
                    db.update(tables.getValue(kind), SQLiteDatabase.CONFLICT_ABORT, values, "${keySql(kind, "") }=?", arrayOf(key))
                } else {
                    db.insert(tables.getValue(kind), SQLiteDatabase.CONFLICT_ABORT, values)
                }
                if (kind != "chat" && chatId != null) {
                    db.execSQL("UPDATE chats SET updatedAt=MAX(updatedAt,?) WHERE id=?", arrayOf(
                        if (kind == "message") payload.getLong("timestamp") else payload.getLong("messageTimestamp"), chatId))
                }
            }
            setRevision(remote)
        } finally { db.execSQL("UPDATE cloud_sync_state SET applying=0 WHERE id=1") }
        return setOfNotNull(chatId)
    }

    private fun messageRows(payload: JSONObject): List<JSONObject> {
        val first = JSONObject(payload.toString()).apply { remove("duplicates") }
        val rows = mutableListOf(first)
        if (payload.has("duplicates")) {
            val duplicates = payload.getJSONArray("duplicates")
            require(duplicates.length() > 0)
            for (i in 0 until duplicates.length()) rows.add(duplicates.getJSONObject(i))
        }
        rows.forEach {
            require(it.getString("chatId") == first.getString("chatId") && it.getLong("timestamp") == first.getLong("timestamp"))
            require(it.keys().asSequence().toSet() == fields.getValue("message").toSet())
        }
        return rows
    }

    private fun recordValues(kind: String, payload: JSONObject): ContentValues {
        require(payload.keys().asSequence().toSet() == fields.getValue(kind).toSet())
        return ContentValues().apply {
            for (field in fields.getValue(kind)) when (val value = payload.get(field)) {
                JSONObject.NULL -> putNull(field)
                is Number -> put(field, value.toLong())
                is String -> put(field, value)
                else -> throw SyncDataError("unsupported_field_type")
            }
        }
    }
}
