package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.tools.ToolInputs
import org.json.JSONArray
import org.json.JSONObject

internal object StudyTool {
    fun execute(context: Context, role: String, action: String, id: String?, data: JSONObject, offset: Int): JSONObject {
        val store = StudyStore(context, role)
        fun bookId() = id ?: throw ToolInputs.Invalid("缺少书目 id，先用 list 查询")
        fun page(rows: List<JSONObject>, size: Int = 20) = JSONObject().put("total", rows.size).put("items", JSONArray(rows.drop(offset).take(size)))
            .put("next_offset", if (rows.size - offset > size) offset + size else JSONObject.NULL)
        return when (action) {
            in StudyAuthorNotes.actions -> store.authorNotes(bookId(), action, data, offset)
            "activity" -> store.recentActivity()
            "delete_book", "delete_chapter", "delete_note", "restore_chapter" -> {
                ToolInputs.expect(data.opt("confirm") == true, "需先用 get 核对书目，确认后填写 details.confirm=true")
                val kind = when (action) {
                    "delete_book" -> "book"
                    "delete_chapter" -> "chapter"
                    "delete_note" -> "note"
                    else -> "restore"
                }
                val target = when (kind) {
                    "book" -> bookId()
                    "note" -> ToolInputs.field(data, "note_id")
                    else -> ToolInputs.field(data, "chapter")
                }
                store.changeContent(bookId(), role, ToolInputs.field(data, "expected_revision"), kind, target,
                    if (kind == "restore") ToolInputs.field(data, "version") else null)
            }
            "note" -> {
                val book = store.book(bookId())
                val noteId = ToolInputs.field(data, "note_id")
                check(!StudyRemoval.noteRemoved(book, noteId)) { "这条批注或回复已删除" }
                val note = book.getJSONArray("notes").objects().firstOrNull { it.getString("id") == noteId }
                    ?: error("此书目中不存在指定批注或回复")
                val replies = book.getJSONArray("notes").objects().filter {
                    it.optString("author") != "user" && it.optString("reply_to") == noteId
                }
                JSONObject(note.toString()).put("book", bookId()).put("saved", true)
                    .put("assistant_reply_ids", JSONArray(replies.map { it.getString("id") }))
                    .put("awaiting_user_reminder", StudyAnnotations.awaitingReminder(book, note.getString("id")))
            }
            "list" -> page(store.books().filter { (data.optString("section").isEmpty() || it.getString("section") == data.getString("section")) &&
                (data.optString("category").isEmpty() || it.getString("category") == data.getString("category")) }.map {
                JSONObject().put("id", it.getString("id")).put("title", it.getString("title")).put("section", it.getString("section")).put("category", it.getString("category"))
                    .put("chapters", it.getJSONArray("chapters").length()).put("ai_read", it.optJSONObject("ai_read")) })
            "get" -> store.book(bookId()).let { book -> JSONObject().put("id", bookId()).put("title", book.getString("title"))
                .put("section", book.getString("section")).put("category", book.getString("category")).put("source", book.getString("source"))
                .put("chapters", page(book.getJSONArray("chapters").objects())).put("ai_read", book.optJSONObject("ai_read"))
                .put("revision", StudyRemoval.revision(book)).put("author", book.getString("author"))
                .put("auto_annotation_replies", store.autoAnnotationReplies()) }
            "create" -> store.create(data.getString("title"), data.getString("section"), data.getString("category"), role, data.optString("source"))
            "read" -> store.readForAI(bookId(), ToolInputs.field(data, "version"), offset)
            "notes" -> store.book(bookId()).let { book -> page(book.getJSONArray("notes").objects().filter { !data.has("version") || it.optString("version") == data.getString("version") }.map {
                JSONObject(it.toString()).apply { remove("lines"); put("quote", it.getString("quote").take(500)); put("quote_preview_only", it.getString("quote").length > 500)
                    put("awaiting_user_reminder", StudyAnnotations.awaitingReminder(book, it.getString("id"))) }
            }, 3) }
            "write" -> {
                val book = store.book(bookId()); check(book.getString("section") == "writing") { "共读原文不可被助手改写，请在写作区创作" }
                // A blank chapter used to append a new chapter and then fail while
                // looking up its receipt by the blank ID. Validate both before saving.
                ToolInputs.expect(data.has("chapter") == data.has("expected_version"),
                    "改稿须同时填 details.chapter 和 details.expected_version，新增章节请省略两项")
                val target = if (data.has("chapter")) ToolInputs.field(data, "chapter") else null
                val expected = if (target != null) ToolInputs.field(data, "expected_version") else null
                val text = data.opt("text") as? String ?: throw ToolInputs.Invalid("details.text 须为正文字符串")
                val saved = store.write(bookId(), target, expected,
                    ToolInputs.field(data, "title"), text, data.optJSONArray("photos") ?: JSONArray(), role, true, data.opt("fiction") == true)
                val chapters = saved.getJSONArray("chapters").objects()
                val chapter = if (target != null) chapters.first { it.getString("id") == target } else chapters.last()
                JSONObject().put("saved", true).put("book", bookId()).put("chapter", chapter.getString("id")).put("version", chapter.getString("version"))
                    .apply { if (StudyAuthorNotes.owns(role, book)) put("author_note", "可凭本次 chapter 和 version 单独留手记，不重复写入正文。") }
            }
            "reply" -> {
                // Invalid parameters are correctable before a write. Do not classify
                // operation conflicts or storage errors as safe to retry.
                val replyTo = ToolInputs.field(data, "reply_to")
                val operation = ToolInputs.field(data, "operation_id")
                ToolInputs.expect(operation.length <= 100, "details.operation_id 最多100个字符，每条批注独立编号，重试复用")
                val parent = store.book(bookId()).getJSONArray("notes").objects().firstOrNull { it.getString("id") == replyTo } ?: error("被回复的批注不存在")
                val saved = store.annotate(bookId(), if (parent.isNull("version")) null else parent.getString("version"),
                    parent.getInt("start"), parent.getInt("end"), parent.getString("quote"), data.optString("text"),
                    data.optString("font", "hand"), data.optString("color", "#486B65"), data.optJSONArray("lines") ?: JSONArray(),
                    data.optJSONArray("photos") ?: JSONArray(), role, operation, replyTo)
                receipt(saved, role, operation)
            }
            "annotate", "review" -> {
                val operation = ToolInputs.field(data, "operation_id")
                ToolInputs.expect(operation.length <= 100, "details.operation_id 最多100个字符，每条批注独立编号，重试复用")
                val anchored = action == "annotate"
                val saved = store.annotate(bookId(), if (anchored) ToolInputs.field(data, "version") else null,
                    if (anchored) ToolInputs.integer("details.start", ToolInputs.field(data,"start")) else 0,
                    if (anchored) ToolInputs.integer("details.end", ToolInputs.field(data,"end")) else 0,
                    if (anchored) data.opt("quote") as? String ?: throw ToolInputs.Invalid("details.quote 须为逐字引文") else "",
                    data.optString("text"),
                    data.optString("font", "hand"), data.optString("color", "#486B65"), data.optJSONArray("lines") ?: JSONArray(),
                    data.optJSONArray("photos") ?: JSONArray(), role, operation)
                receipt(saved, role, operation)
            }
            "schedule" -> {
                val minutes = ToolInputs.integer("details.minutes", ToolInputs.field(data,"minutes"), 1..10080)
                val purpose = ToolInputs.field(data,"purpose")
                ToolInputs.expect(purpose.length <= 1000, "details.purpose 最多1000字")
                store.schedule(bookId(), minutes, purpose)
                JSONObject().put("scheduled", true)
            }
            else -> throw ToolInputs.Invalid("未知共读/写作操作，可用 action=help 查看书房操作")
        }
    }

    private fun receipt(book: JSONObject, author: String, operation: String): JSONObject {
        val note = book.getJSONArray("notes").objects().single { it.getString("author") == author && it.getString("operation") == operation }
        val chapter = book.getJSONArray("chapters").objects().firstOrNull { c -> c.getString("version") == note.optString("version") ||
            c.getJSONArray("history").let { a -> (0 until a.length()).any { a.getString(it) == note.optString("version") } } }
        return JSONObject().put("saved", true).put("book", book.getString("id"))
            .put("chapter", chapter?.getString("id") ?: JSONObject.NULL).put("version", note.opt("version"))
            .put("reply_to", note.opt("reply_to")).put("reply_id", note.getString("id")).put("author", author)
            .put("operation_id", operation).put("saved_at", note.getLong("at")).put("book_unread_count", book.optInt("unread"))
    }
}
