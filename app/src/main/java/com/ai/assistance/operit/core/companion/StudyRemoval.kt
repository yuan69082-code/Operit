package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Pure projections. Bind actor to the UI or private tool runtime, load by role and
 * compare the preview under the store lock. Never use the request as the source row. */
internal object StudyRemoval {
    private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // JSON objects can be reordered by Android persistence and the JVM parser.
    // Length-prefix strings so escaping differences cannot change the fingerprint.
    private fun StringBuilder.appendCanonical(value: Any) {
        when (value) {
            is JSONObject -> {
                append('{')
                for (key in value.keys().asSequence().sorted()) {
                    appendCanonical(key)
                    appendCanonical(value.get(key))
                }
                append('}')
            }
            is JSONArray -> {
                append('[')
                for (index in 0 until value.length()) appendCanonical(value.get(index))
                append(']')
            }
            is String -> append('s').append(value.length).append(':').append(value)
            is Number -> append('n').append(value.toString().toBigDecimal().stripTrailingZeros()).append(';')
            is Boolean -> append(if (value) 't' else 'f')
            JSONObject.NULL -> append('z')
            else -> error("不支持的记录字段类型")
        }
    }

    fun revision(row: JSONObject): String = digest(buildString { appendCanonical(row) })

    private fun recordFingerprint(row: JSONObject): String {
        val identity = row.getString("owner")
        val copy = JSONObject(row.toString())
        for (field in listOf("owner", "author", "added_by", "edited_by", "updated_by"))
            if (copy.optString(field) == identity) copy.put(field, "assistant")
        return revision(copy)
    }

    private fun checkScope(role: String, row: JSONObject) {
        require(role.isNotBlank() && role !in setOf("user", "source") && !role.startsWith("group:"))
        require(row.getString("id").isNotBlank() && (!row.has("owner") || row.getString("owner") == role)) {
            "记录不属于当前角色"
        }
    }

    private fun authorize(role: String, actor: String, row: JSONObject, expected: String) {
        checkScope(role, row)
        require(actor == "user" || actor == role) { "不能代其他角色删除" }
        check(!row.optBoolean("deleted") && revision(row) == expected) { "内容已变化，请刷新后重新确认" }
    }

    private fun rows(row: JSONObject, field: String): List<JSONObject> {
        val array = row.getJSONArray(field)
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun strings(row: JSONObject, field: String): List<String> {
        val array = row.optJSONArray(field) ?: return emptyList()
        return (0 until array.length()).map { array.getString(it) }
    }

    // Role ids differ between paired phones. Never send the caller's raw operation text.
    private fun operationKey(author: String, operation: String) =
        digest((if (author == "user") "user:" else "assistant:") + operation)

    fun versionRemoved(book: JSONObject, version: String) =
        book.optBoolean("deleted") || book.optJSONObject("removed")?.let { version in strings(it, "versions") } == true

    fun noteRemoved(book: JSONObject, id: String) =
        book.optBoolean("deleted") || book.optJSONObject("removed")?.let { id in strings(it, "notes") } == true

    fun operationRemoved(book: JSONObject, author: String, operation: String): Boolean =
        book.optBoolean("deleted") || book.optJSONObject("removed")?.let {
            operationKey(author, operation) in strings(it, "operations")
        } == true

    /** Target is a book, chapter or note ID. Imported originals and private journals
     * live outside this manifest. A removed chapter keeps other people's comments. */
    fun removeBook(role: String, actor: String, book: JSONObject, expected: String,
                   kind: String, target: String): JSONObject {
        authorize(role, actor, book, expected)
        require(target.isNotBlank() && kind in setOf("book", "chapter", "note"))
        val all = kind == "book"
        val chapters = rows(book, "chapters").filter { all || kind == "chapter" && it.getString("id") == target }
        val notes = rows(book, "notes").filter { all || kind == "note" && it.getString("id") == target }
        require(if (all) target == book.getString("id") else chapters.size + notes.size == 1) { "删除目标不存在" }
        if (actor != "user") {
            require((!all || book.getString("author") == actor) &&
                chapters.all { it.getString("author") == actor } && notes.all { it.getString("author") == actor }) {
                "只能删除自己的作品或留言，不能代删他人的内容"
            }
        }
        val versions = chapters.flatMap { strings(it, "history") + it.getString("version") }
        val removals = JSONObject().put("owner", role).put("book", all)
            .put("versions", JSONArray(versions))
            .put("notes", JSONArray(notes.map { it.getString("id") }))
            .put("operations", JSONArray(notes.map { operationKey(it.getString("author"), it.getString("operation")) }))
            .put("events", JSONArray(if (all) rows(book, "events").map { it.getString("id") } else emptyList<String>()))
        return mergeBook(role, JSONObject(book.toString()).put("removed", removals), book)
    }

    /** Run after the existing merge, also for a clean local snapshot. Keep the
     * manifest key enumerable for sync even when the visible book is gone. */
    fun mergeBook(role: String, merged: JSONObject, vararg replicas: JSONObject): JSONObject {
        val inputs = listOf(merged) + replicas
        val receipts = inputs.mapNotNull {
            checkScope(role, it)
            require(it.getString("id") == merged.getString("id"))
            it.optJSONObject("removed")?.also { r -> require(r.getString("owner") == role) }
        }
        if (receipts.isEmpty()) return merged
        val removed = JSONObject().put("owner", role).put("book", receipts.any { it.optBoolean("book") })
        fun union(key: String) = receipts.flatMap { strings(it, key) }.toMutableSet()
        val versions = union("versions")
        val noteIds = union("notes")
        val operations = union("operations")
        val eventIds = union("events")
        val out = JSONObject(merged.toString()).put("removed", removed)
        // An offline new revision of the same chapter ID was never confirmed for deletion.
        val chapters = inputs.flatMap { rows(it, "chapters") }.filter { it.getString("version") !in versions }
            .distinctBy { it.getString("id") }.map { head ->
                JSONObject(head.toString()).put("history", JSONArray(strings(head, "history").filterNot { it in versions }))
            }
        val allNotes = inputs.flatMap { rows(it, "notes") }.distinctBy { it.getString("id") }
        // A retried operation on an offline phone can carry another UUID and wake.
        allNotes.filter { operationKey(it.getString("author"), it.getString("operation")) in operations }
            .forEach { noteIds.add(it.getString("id")) }
        val notes = allNotes.filterNot { it.getString("id") in noteIds }.map { note ->
            JSONObject(note.toString()).apply {
                if (optString("version") in versions) put("quote", "").put("anchor_deleted", true)
                if (optString("reply_to") in noteIds) put("parent_deleted", true)
            }
        }
        val events = rows(out, "events")
        events.filter { it.optString("chapter") in versions || it.optString("note") in noteIds }
            .forEach { eventIds.add(it.getString("id")) }
        do {
            val changed = eventIds.addAll(events.filter { it.optString("recovery_of") in eventIds }.map { it.getString("id") })
        } while (changed)
        val deleted = removed.getBoolean("book") && chapters.isEmpty() && notes.isEmpty()
        if (deleted) eventIds.addAll(events.map { it.getString("id") })
        for ((field, ids) in mapOf("versions" to versions, "notes" to noteIds, "operations" to operations, "events" to eventIds))
            removed.put(field, JSONArray(ids.sorted()))
        if (deleted) return JSONObject().put("id", merged.getString("id")).put("title", "")
            .put("deleted", true).put("removed", removed).put("chapters", JSONArray())
            .put("section", "removed").put("category", "removed").put("author", role).put("source", "")
            .put("notes", JSONArray()).put("events", JSONArray())
        if (out.optBoolean("deleted") || !out.has("section") || out.optString("title").isBlank()) {
            val live = inputs.first { !it.optBoolean("deleted") && it.optString("title").isNotBlank() }
            for (field in listOf("title", "section", "category", "author", "source", "updated"))
                if (live.has(field)) out.put(field, live.get(field))
        }
        out.remove("deleted")
        out.put("chapters", JSONArray(chapters)).put("notes", JSONArray(notes))
            .put("events", JSONArray(events.filterNot { it.getString("id") in eventIds }))
        if (out.optString("user_read") in versions) out.remove("user_read")
        if (out.optJSONObject("ai_read")?.optString("version").orEmpty() in versions) out.remove("ai_read")
        if (out.has("user_viewed_versions"))
            out.put("user_viewed_versions", JSONArray(strings(out, "user_viewed_versions").filterNot { it in versions }))
        val goneUnread = rows(merged, "chapters").count { it.getString("version") in versions &&
            it.getString("author") == role && it.optBoolean("published") && !StudyAnnotations.viewed(merged, it.getString("version"))
        } + rows(merged, "notes").count {
            it.getString("id") in noteIds && StudyAnnotations.unread(merged, it)
        }
        out.put("unread", maxOf(notes.count { StudyAnnotations.unread(merged, it) }, merged.optInt("unread") - goneUnread))
        return out
    }

    /** Keep this receipt separate from both the document and its immutable archive.
     * Legacy reading rows have no creator proof. A URL or last editor is not authorship. */
    fun removeRecord(role: String, actor: String, kind: String, row: JSONObject,
                     expected: String, diaryGranted: Boolean = false): JSONObject {
        authorize(role, actor, row, expected)
        require(row.getString("owner") == role)
        require(kind == "diary" || kind == "entry")
        val diary = kind == "diary"
        if (actor != "user") {
            val allowed = if (diary) diaryGranted && row.getString("author") == actor &&
                row.optString("edited_by", actor) == actor
            else row.optString("added_by") == actor && row.optString("user_note").isBlank()
            require(allowed) { "无法确认删除权限，请由用户核对" }
        }
        return JSONObject().put("id", row.getString("id")).put("owner", role).put("kind", kind)
            .put("deleted", true).put("origin", row.getLong(if (diary) "created" else "added"))
            .put("revision", if (diary) row.getLong("version") else row.optLong("_research_revision"))
            .put("fingerprint", recordFingerprint(row))
    }

    /** A fresh explicit import can reuse a URL-derived id. Never apply an old
     * receipt to that import, a later edit, or an unverified same-version fork. */
    fun mergeRecord(role: String, kind: String, row: JSONObject, tombstone: JSONObject): JSONObject {
        checkScope(role, row)
        checkScope(role, tombstone)
        require(kind in setOf("diary", "entry") && tombstone.getString("kind") == kind &&
            tombstone.getBoolean("deleted") && tombstone.getString("id") == row.getString("id") &&
            row.getString("owner") == role && tombstone.getString("owner") == role)
        if (row.optBoolean("deleted")) return row
        val diary = kind == "diary"
        if (row.getLong(if (diary) "created" else "added") != tombstone.getLong("origin")) return row
        val current = if (diary) row.getLong("version") else row.optLong("_research_revision")
        return if (recordFingerprint(row) == tombstone.getString("fingerprint") ||
            current > 0 && current < tombstone.getLong("revision")) tombstone else row
    }
}
