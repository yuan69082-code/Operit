package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.YearReview
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.time.Instant
import java.time.ZoneId

/** Called with one live manifest under its native lock. Immutable bodies are
 * persisted before publishing the new version in the manifest. */
internal class StudyEdits(
    private val role: String,
    private val book: JSONObject,
    private val read: (String) -> JSONObject,
    private val write: (JSONObject) -> Unit
) {
    private val chapters get() = StudyAnnotations.rows(book.optJSONArray("chapters"))
    private val notes get() = StudyAnnotations.rows(book.optJSONArray("notes"))
    private val writing get() = book.optString("section") == "writing" && book.optString("author") in setOf("user", role)
    private val id = book.getString("id")

    init {
        check(!book.optBoolean("deleted") && (!book.has("owner") || book.getString("owner") == role))
    }

    private fun history(row: JSONObject): List<String> = row.getJSONArray("history").let { array ->
        (0 until array.length()).map { array.getString(it) }
    }

    private fun body(head: JSONObject, version: String): JSONObject {
        require(version == head.getString("version") || version in history(head)) { "旧稿不属于所选章节" }
        return read(version).also {
            check(it.getString("id") == head.getString("id") && it.getString("version") == version) { "章节与版本不符" }
        }
    }

    fun remove(actor: String, kind: String, target: String, expected: String): JSONObject {
        val removed = StudyRemoval.removeBook(role, actor, book, expected, kind, target)
        // A later assistant edit cannot transfer ownership of a user's earlier draft.
        if (actor == role && kind != "note") {
            for (head in chapters.filter { kind == "book" || it.getString("id") == target }) {
                require((history(head) + head.getString("version")).all { body(head, it).getString("author") == role }) {
                    "章节中还有别人的原稿，不能代删"
                }
            }
        }
        return removed
    }

    private fun append(head: JSONObject, source: JSONObject, actor: String, edit: String): String {
        val version = UUID.randomUUID().toString()
        val prior = head.getString("version")
        val copy = JSONObject(source.toString()).put("version", version).put("at", System.currentTimeMillis())
            .put("copied_from", source.getString("version")).put("edited_by", actor).put("edit", edit)
        // Publication is a separate user decision. Recovering a draft never publishes it.
        if (edit == "restore") copy.put("published", false)
        write(copy)
        head.getJSONArray("history").put(prior)
        head.put("version", version).put("title", copy.getString("title"))
            .put("author", copy.getString("author")).put("published", copy.getBoolean("published"))
        book.put("updated", copy.getLong("at"))
        return version
    }

    fun restore(actor: String, chapter: String, version: String, expected: String): String {
        require(writing && actor in setOf("user", role)) { "只可恢复本书的写作稿" }
        check(StudyRemoval.revision(book) == expected) { "作品已变化，请刷新后再恢复" }
        val head = chapters.single { it.getString("id") == chapter }
        require(version in history(head)) { "请选择本章的一版旧稿" }
        val original = body(head, version)
        require(actor == "user" || (head.getString("author") == role && original.getString("author") == role)) {
            "只能恢复自己的旧稿"
        }
        head.remove("year_title")
        head.remove("year_text")
        return append(head, original, actor, "restore")
    }

    private fun epoch(row: JSONObject, field: String) = row.optString("year_$field",
        if (row.has("version")) row.getString("version") else row.getString("id"))

    fun fields(): List<YearReview.Field> = buildList {
        val title = book.getString("title")
        fun field(name: String, label: String, version: String, text: String, fiction: Boolean, at: Long = 0L) {
            if (text.isBlank()) return
            val mode = if (fiction) CalendarYears.Source.FICTION else CalendarYears.Source.PROSE
            val day = at.takeIf { !fiction && it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }
            add(YearReview.Field("study:$id", name, label, Snapshot(version, text), CalendarYears.Context(mode, day)))
        }
        if (writing) {
            field("title", "写作 · 书名", epoch(book, "title"), title, true)
            for (head in chapters) {
                val chapter = body(head, head.getString("version"))
                if (chapter.getString("author") !in setOf(role, "user")) continue
                val label = "写作 · $title · " + chapter.getString("title")
                for (part in listOf("title", "text")) {
                    field("chapter:" + head.getString("id") + ":" + part, label + if (part == "title") "（章名）" else "（正文）",
                        epoch(head, part), chapter.getString(part), chapter.optBoolean("fiction", true),
                        if (chapter.has("copied_from")) 0L else chapter.optLong("at"))
                }
            }
        }
        for (note in notes) if (note.getString("author") in setOf(role, "user")) {
            field("note:" + note.getString("id"), "书房 · $title · 留言", note.optString("year_text", note.getString("id")),
                note.getString("text"), false, note.optLong("at"))
        }
    }

    fun revise(name: String, expected: Snapshot, replacement: String, mutation: String): String? {
        require(mutation.isNotBlank() && expected.text != replacement)
        val receipt = StudyRemoval.revision(JSONObject().put("operation", mutation).put("field", name).put("book", id)
            .put("version", expected.version).put("before", expected.text).put("after", replacement))
        val receipts = book.optJSONObject("year_receipts") ?: JSONObject()
        if (receipts.has(receipt)) return receipts.getString(receipt)
        val parts = name.split(':')
        val token = UUID.randomUUID().toString()
        when {
            name == "title" && writing -> {
                if (epoch(book, name) != expected.version || book.getString(name) != expected.text) return null
                require(replacement.length in 1..200)
                book.put(name, replacement).put("year_title", token)
            }
            parts.size == 2 && parts[0] == "note" -> {
                val note = notes.singleOrNull { it.getString("id") == parts[1] } ?: return null
                if (note.optString("year_text", parts[1]) != expected.version || note.getString("text") != expected.text ||
                    note.getString("author") !in setOf(role, "user")) return null
                require(replacement.length <= 10000)
                note.put("text", replacement).put("year_text", token)
            }
            parts.size == 3 && parts[0] == "chapter" && writing && parts[2] in setOf("text", "title") -> {
                val head = chapters.singleOrNull { it.getString("id") == parts[1] } ?: return null
                val part = parts[2]
                if (epoch(head, part) != expected.version) return null
                val original = body(head, head.getString("version"))
                if (original.getString(part) != expected.text || original.getString("author") !in setOf(role, "user")) return null
                require(replacement.length <= if (part == "text") 50000 else 200)
                // Updating a title must not invalidate the separately previewed body.
                val other = if (part == "text") "title" else "text"
                head.put("year_$other", epoch(head, other))
                append(head, JSONObject(original.toString()).put(part, replacement), "user", "calendar")
                head.put("year_$part", token)
            }
            else -> return null
        }
        book.put("year_receipts", receipts.put(receipt, token))
        return token
    }
}
