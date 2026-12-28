package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Saved annotation identity is shared by delivery, replies and per-note reading markers. */
internal object StudyAnnotations {
    fun excerpt(text: String): String = if (text.length <= 800) text else
        text.substring(0, text.offsetByCodePoints(0, minOf(800, text.codePointCount(0, text.length))))

    /** reply_id is the historical field name for any saved note. Only reply_to
     * identifies an actual response, and neither implies a read receipt. */
    fun material(role: String, row: JSONObject): JSONObject {
        val id = row.getString("reply_id")
        val parent = (row.opt("reply_to") as? String)?.takeIf { it.isNotBlank() }
        val locator = JSONObject().put("tool", "companion_study note").put("book", row.getString("book"))
            .put("note_id", id)
        if (parent != null) locator.put("reply_id", id).put("reply_to", parent)
        return JSONObject().put("id", "material:study:$id")
            .put("type", if (parent == null) "saved_study_note" else "saved_study_reply")
            .put("owner", role).put("author", row.getString("author"))
            .put("at", row.getLong("at")).put("text", row.getString("text_excerpt"))
            .put("status", "retrieved").put("save_state", if (parent == null) "note_saved" else "reply_saved")
            .put("locator", locator)
    }

    fun rows(array: JSONArray?): List<JSONObject> = if (array == null) emptyList() else
        (0 until array.length()).map { array.getJSONObject(it) }

    fun isAnnotation(event: JSONObject) = !event.isNull("note") && event.optString("note").isNotBlank()

    fun awaitingReminder(book: JSONObject, noteId: String): Boolean = rows(book.optJSONArray("events"))
        .any { it.optString("note") == noteId && it.optString("state") == "held" }

    fun answered(book: JSONObject): Set<String> = rows(book.optJSONArray("notes"))
        .filter { it.optString("author") != "user" && !it.isNull("reply_to") }
        .mapTo(mutableSetOf()) { it.getString("reply_to") }

    fun needsRecovery(event: JSONObject): Boolean =
        event.optString("state") in setOf("failed", "unknown") && !event.has("recovery_requested")

    fun reminders(book: JSONObject): List<JSONObject> {
        val answered = answered(book)
        return rows(book.optJSONArray("events")).filter {
            isAnnotation(it) && it.getString("note") !in answered &&
                (it.optString("state") in setOf("held", "pending", "deferred") || needsRecovery(it))
        }
    }

    fun deliverable(event: JSONObject, auto: Boolean, now: Long): Boolean {
        if (isAnnotation(event) && !auto && event.optString("delivery") != "batch") return false
        return when (event.optString("state")) {
            "pending" -> event.getLong("at") <= now
            "deferred" -> isAnnotation(event) && event.has("retry_at") && event.getLong("retry_at") <= now
            else -> false
        }
    }

    fun next(events: List<JSONObject>, auto: Boolean, now: Long): List<JSONObject> {
        val pending = events.filter { deliverable(it, auto, now) }
        val first = pending.firstOrNull() ?: return emptyList()
        if (!isAnnotation(first)) return pending.takeWhile { !isAnnotation(it) }.take(20)
        // Each target needs its own read, reply and possibly a chapter lookup. Keep within
        // one tool budget and leave the rest pending. A missed target gets a turn by itself.
        if (first.optString("delivery") != "batch" || first.has("retry_at")) return listOf(first)
        return pending.takeWhile { isAnnotation(it) && it.optString("delivery") == "batch" && !it.has("retry_at") }.take(3)
    }

    fun unread(book: JSONObject, note: JSONObject): Boolean {
        if (note.optString("author") == "user") return false
        if (note.has("user_seen")) return !note.getBoolean("user_seen")
        // Earlier releases only stored a book-wide unread flag. Retain that unread state
        // until the user actually opens these old notes; do not invent an old read time.
        return book.optInt("unread") > 0
    }

    fun viewed(book: JSONObject, version: String): Boolean = book.optString("user_read") == version ||
        book.optJSONArray("user_viewed_versions")?.let { a -> (0 until a.length()).any { a.getString(it) == version } } == true

    data class Thread(val root: JSONObject, val replies: List<JSONObject>) {
        val notes get() = listOf(root) + replies
    }

    fun threads(notes: List<JSONObject>): List<Thread> {
        val byId = notes.associateBy { it.getString("id") }
        fun root(note: JSONObject): JSONObject {
            var current = note
            val visited = mutableSetOf<String>()
            while (true) {
                check(visited.add(current.getString("id"))) { "批注回复链存在循环" }
                val parent = byId[current.optString("reply_to")] ?: return current
                current = parent
            }
        }
        return notes.groupBy { root(it).getString("id") }.map { (id, group) ->
            Thread(byId.getValue(id), group.filterNot { it.getString("id") == id }.sortedBy { it.optLong("at") })
        }.sortedBy { it.root.optLong("at") }
    }
}
