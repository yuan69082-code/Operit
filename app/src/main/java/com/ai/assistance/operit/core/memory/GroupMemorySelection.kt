package com.ai.assistance.operit.core.memory

import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.operit.core.group.GroupGamePrivacy
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.repository.SelectedMemoryOriginal
import org.json.JSONObject

/** Only for user-selected messages after choosing a current group member.
 * Automatic capture and private quote attribution remain private-chat only. */
internal class GroupMemorySelection(private val db: SupportSQLiteDatabase) {
    private val store = DailyMemoryStore(db)

    fun verify(group: String, chat: String, messages: List<ChatMessage>) = store.transaction {
        messages.map { message ->
            SelectedMemoryOriginal.capture(original(group, chat, message), chat, message)
        }
    }

    // Caller holds the pool and binding locks and has checked the speaker and writer.
    fun collect(actor: String, group: String, chat: String, messages: List<ChatMessage>): Int = store.transaction {
        require(group.isNotBlank() && chat.isNotBlank() && messages.isNotEmpty())
        val config = requireNotNull(store.config(actor)) { "这位助手未启用当日记忆库。" }
        require(config.getString("profile") == DailyMemoryContract.profile(actor) &&
            config.getInt("enabled") == 1 && config.getInt("pool_enabled") == 1) { "这位助手的今日池已暂停。" }
        val scope = store.identityScope(actor)
        messages.count { message ->
            require(message.timestamp >= config.getLong("pool_changed_at")) { "所选发言早于本次开启今日池的时间，请重新选取。" }
            val id = original(group, chat, message)
            var added = false
            var visible = false
            spans(message.content) { span ->
                visible = true
                val identity = "group_user:$group:$chat:${message.timestamp}:${message.selectedVariantIndex}:${span.start}:" +
                    DailyMemoryContract.hash(span.text)
                val key = DailyMemoryContract.hash("$scope:$identity")
                val existing = db.query("SELECT status FROM dm_source WHERE actor=? AND id=?", arrayOf(actor, key))
                    .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                require(existing != "outside_pool") { "这段发言在今日池收集范围外。" }
                if (existing == null) {
                    store.putSource(actor, JSONObject().put("id", key).put("chat", chat)
                        .put("message", id).put("generation", 1).put("variant", message.selectedVariantIndex)
                        .put("author", "group_user").put("at", message.timestamp)
                        .put("start", span.start).put("text", span.text))
                    added = true
                }
            }
            require(visible) { "有发言没有可核对的群聊正文，请重新选择。" }
            added
        }
    }

    private fun original(group: String, chat: String, message: ChatMessage): Long {
        require(message.sender == "user" && message.content.isNotBlank())
        // Compare in SQLite so even long messages never need to fit in a CursorWindow.
        return db.query("""SELECT m.messageId, m.selectedVariantIndex=? AND
            (CASE WHEN m.selectedVariantIndex=0 THEN m.content ELSE v.content END)=?
            FROM messages m JOIN chats h ON h.id=m.chatId
            LEFT JOIN message_variants v ON v.chatId=m.chatId AND v.messageTimestamp=m.timestamp
              AND v.variantIndex=m.selectedVariantIndex AND m.selectedVariantIndex!=0
            WHERE h.characterGroupId=? AND m.chatId=? AND m.timestamp=? AND m.sender='user'
              AND m.displayMode='NORMAL' LIMIT 2""",
            arrayOf<Any>(message.selectedVariantIndex, message.content, group, chat, message.timestamp)
        ).use { cursor ->
            require(cursor.moveToFirst() && cursor.getInt(1) == 1) { "群聊或所选发言已变化，请重新选择。" }
            val id = cursor.getLong(0)
            require(!cursor.moveToNext()) { "同一时间有多条发言，无法核实原件。" }
            id
        }
    }

    private fun spans(text: String, emit: (DailyMemorySourceFilter.Span) -> Unit) {
        val points = text.codePointCount(0, text.length)
        var position = 0
        var start = 0
        var parser = ""
        while (position < text.length) {
            // Match ordinary daily capture. One Unicode point can span two UTF-16 units.
            val end = text.offsetByCodePoints(position, minOf(2960, points - start))
            val part = DailyMemorySourceFilter.read(text.substring(position, end), start, parser, end == text.length)
            check(part.consumed > 0)
            part.spans.filter { it.text.isNotBlank() && GroupGamePrivacy.publicText(it.text) == it.text.trim() }.forEach(emit)
            position = text.offsetByCodePoints(position, part.consumed)
            start += part.consumed
            parser = part.state
        }
    }
}
