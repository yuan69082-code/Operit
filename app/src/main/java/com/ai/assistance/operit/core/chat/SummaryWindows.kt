package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.UserInnerThought

/** Request-only windows. Bound the cold path *before* segment generation, cache lookup and review. */
internal object SummaryWindows {
    const val CHARS = 48_000
    const val ROWS = 128

    fun source(message: ChatMessage, chatId: String?, allowThoughts: Boolean, privateChat: Boolean = true): ChatMessage {
        // Process whole markup before slicing so a split cannot expose hidden data.
        val body = if (message.sender == "user") {
            UserInnerThought.forModel(message.content, allowThoughts).replace(ChatMarkupRegex.memoryTag, "")
        } else ChatUtils.removeThinkingContent(message.content)
        val clean = com.ai.assistance.operit.util.VoiceCallMessageText.forSummary(message.sender,
            ChatUtils.stripOpenAiResponsesProtocolMarkup(ChatUtils.stripGeminiThoughtSignatureMeta(body)))
        if (privateChat && !chatId.isNullOrBlank() && SummaryTriggerPolicy.hasSavedTools(message)) {
            return message.copy(content = ToolHistoryView.dialogue(clean, message.timestamp))
        }
        if (message.sender != "ai" || clean.length <= 4096 || chatId.isNullOrBlank()) {
            return if (clean == message.content) message else message.copy(content = clean)
        }
        val turn = PromptTurn(PromptTurnKind.TOOL_RESULT, clean, metadata = mapOf(
            PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY to message.timestamp,
            PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY to message.completedAt
        ))
        return message.copy(content = HistoricalToolResultContext.compact(listOf(turn), chatId).single().content)
    }

    fun plan(messages: List<ChatMessage>): List<List<ChatMessage>> {
        val windows = mutableListOf<List<ChatMessage>>()
        var pending = mutableListOf<ChatMessage>()
        var chars = 0
        fun flush() {
            if (pending.isNotEmpty()) windows.add(pending)
            pending = mutableListOf()
            chars = 0
        }
        for (message in messages) {
            val text = message.content
            // Keep ordinary messages intact. A single oversized turn can contain no user boundary.
            if (chars + text.length > CHARS || pending.size == ROWS) flush()
            var start = 0
            while (text.length - start > CHARS) {
                var end = start + CHARS
                if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
                pending.add(message.copy(content = text.substring(start, end)))
                flush()
                start = end
            }
            pending.add(if (start == 0) message else message.copy(content = text.substring(start)))
            chars += text.length - start
        }
        flush()
        return windows
    }
}
