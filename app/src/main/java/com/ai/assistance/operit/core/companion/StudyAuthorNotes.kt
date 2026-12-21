package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Explicit writing notes only. Neither the book, its revision bodies nor its public annotation queue owns this journal. */
internal class StudyAuthorNotes(
    private val role: String,
    private val book: JSONObject,
    private val readRevision: (String) -> JSONObject
) {
    companion object {
        val actions = setOf("author_note", "author_notes", "continue")
        private val fields = listOf("intent", "foreshadowing", "discarded", "reason", "next")
        private val forbidden = Regex("""<\s*/?\s*(think(?:ing)?|reasoning|analysis|companion_note|operit_state_report|tool\w*)\b""", RegexOption.IGNORE_CASE)
        fun owns(role: String, book: JSONObject): Boolean = role.isNotBlank() && role !in setOf("user", "source") &&
            book.optString("section") == "writing" && book.optString("author") == role
        fun privateResult(tool: String?, text: String) = tool == "companion_study" && text.contains("\"writer_only\":true")
    }

    init { require(owns(role, book)) { "创作手记仅供本助手自己的写作书目使用" } }

    private val chapters = StudyAnnotations.rows(book.getJSONArray("chapters"))
    private fun target(data: JSONObject): JSONObject? {
        require(!data.has("version") || data.has("chapter")) { "指定版本时须同时指定章节" }
        if (!data.has("chapter")) return null
        val head = requireNotNull(chapters.singleOrNull { it.getString("id") == data.opt("chapter") }) { "章节不属于该作品" }
        if (data.has("version")) {
            val version = data.opt("version")
            val old = head.getJSONArray("history")
            require(version is String && (head.getString("version") == version ||
                (0 until old.length()).any { old.getString(it) == version })) { "版本不属于该章节" }
            require(readRevision(version).getString("author") == role) { "只能绑定本人创作的版本" }
        }
        return head
    }

    fun append(journal: JSONObject, data: JSONObject, now: Long): JSONObject {
        require(data.keys().asSequence().all { it in fields || it in setOf("chapter", "version", "operation_id") }) {
            "只记录作者明确填写的创作手记"
        }
        val head = target(data)
        require(head == null || data.has("version") || head.getString("author") == role) { "只能给本人创作的章节写手记" }
        val operation = data.opt("operation_id")
        require(operation is String && operation.isNotBlank() && operation.length <= 100) { "手记需要唯一 operation_id" }
        require(fields.any(data::has) && data.has("discarded") == data.has("reason")) { "至少填写一个想法，舍弃方向与原因须成对填写" }
        val entry = JSONObject().put("operation_id", operation).put("chapter", data.opt("chapter")).put("version", data.opt("version"))
        for (key in fields) if (data.has(key)) {
            val text = data.opt(key)
            require(text is String && text.isNotBlank() && !forbidden.containsMatchIn(text)) { "请只填创作想法，不导入推理或工具内容" }
            entry.put(key, text)
        }
        require(fields.sumOf { entry.optString(it).length } <= 1200) { "每篇手记最多1200字" }
        val items = journal.optJSONArray("entries") ?: JSONArray()
        val prior = StudyAnnotations.rows(items).firstOrNull { it.getString("operation_id") == operation }
        if (prior != null) {
            require((fields + listOf("chapter", "version")).all { prior.opt(it) == entry.opt(it) }) { "同一操作不能更换手记内容；改变想法请用新编号追加" }
        } else journal.put("entries", items.put(entry.put("at", now)))
        return JSONObject().put("saved", true).put("book", book.getString("id")).put("operation_id", operation)
            .put("at", (prior ?: entry).getLong("at"))
    }

    private fun newest(journal: JSONObject) = StudyAnnotations.rows(journal.optJSONArray("entries")).asReversed()
    private fun result() = JSONObject().put("writer_only", true).put("book", book.getString("id"))

    fun history(journal: JSONObject, filter: JSONObject, offset: Int): JSONObject {
        require(offset >= 0 && filter.keys().asSequence().all { it == "chapter" || it == "version" })
        target(filter)
        val rows = newest(journal).filter { row ->
            (!filter.has("chapter") || row.opt("chapter") == filter.opt("chapter")) &&
                (!filter.has("version") || row.opt("version") == filter.opt("version"))
        }
        return result().put("total", rows.size).put("items", JSONArray(rows.drop(offset).take(3)))
            .put("next_offset", if (rows.size - offset > 3) offset + 3 else JSONObject.NULL)
    }

    /** Only the selected published ending, plus the latest entry at each relevant scope.
     * Old drafts stay available through history, never mixed into the current ending. */
    fun continuation(journal: JSONObject, data: JSONObject): JSONObject {
        require(data.keys().asSequence().all { it == "chapter" }) { "续写只需指定书目，可选章节" }
        val chapter = target(data) ?: chapters.lastOrNull { it.optBoolean("published") }
        val result = result()
        if (chapter != null) {
            require(chapter.optBoolean("published")) { "不能自动带入未发布的草稿" }
            val version = chapter.getString("version")
            val source = readRevision(version)
            val text = source.getString("text")
            val tail = text.takeLast(600).dropWhile(Char::isLowSurrogate)
            result.put("chapter", chapter.getString("id")).put("version", version).put("author", source.getString("author"))
                .put("tail", tail).put("offset", text.length - tail.length)
        }
        val selected = newest(journal).asSequence().filter { row ->
            !row.has("chapter") || row.opt("chapter") == result.opt("chapter") &&
                (!row.has("version") || row.opt("version") == result.opt("version"))
        }.distinctBy { it.has("chapter") to it.has("version") }.take(3).map { row ->
            val copy = JSONObject(row.toString())
            for (key in fields) if (copy.optString(key).length > 80)
                copy.put(key, copy.getString(key).take(80).dropLastWhile(Char::isHighSurrogate) + "…")
            copy
        }.toList()
        return result.put("notes", JSONArray(selected)).put("guide", "末段和手记是节选。手记仅供本人创作参考，勿带入正文、留言或公开表达。历史用 author_notes 查。")
    }
}
