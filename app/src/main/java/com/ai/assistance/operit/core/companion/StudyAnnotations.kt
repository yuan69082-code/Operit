package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Saved annotation identity is shared by delivery, replies and per-note reading markers. */
internal object StudyAnnotations {
    fun rows(array: JSONArray?): List<JSONObject> = if (array == null) emptyList() else
        (0 until array.length()).map { array.getJSONObject(it) }

    fun isAnnotation(event: JSONObject) = !event.isNull("note") && event.optString("note").isNotBlank()

    fun awaitingReminder(book: JSONObject, noteId: String): Boolean = rows(book.optJSONArray("events"))
        .any { it.optString("note") == noteId && it.optString("state") == "held" }

    fun deliverable(event: JSONObject, auto: Boolean, now: Long): Boolean =
        event.optString("state") == "pending" && event.getLong("at") <= now &&
            (!isAnnotation(event) || auto || event.optString("delivery") == "batch")

    fun next(events: List<JSONObject>, auto: Boolean, now: Long): List<JSONObject> {
        val pending = events.filter { deliverable(it, auto, now) }
        val first = pending.firstOrNull() ?: return emptyList()
        // Automatic mode gives each annotation its own turn; a manual reminder batches work.
        if (isAnnotation(first) && first.optString("delivery") != "batch") return listOf(first)
        return pending.takeWhile { !isAnnotation(it) || it.optString("delivery") == "batch" }.take(20)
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
