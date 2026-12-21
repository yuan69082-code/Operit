package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.companion.StudyAuthorNotes
import com.ai.assistance.operit.util.ChatMarkupRegex as Markup
import com.ai.assistance.operit.util.ChatUtils

/** Read-only views. A receipt is evidence of a past result, never a new native tool call. */
internal object ToolHistoryView {
    private val historyPage = Regex("\"(?:messages|message_at)\"\\s*:")
    private val attachment = Regex("""<attachment\b[^>]*?/>|<attachment\b[^>]*>[\s\S]*?</attachment>""", RegexOption.IGNORE_CASE)
    private const val LIMIT = 480

    fun withoutAttachments(text: String): String =
        text.replace(attachment, "").replace(Markup.workspaceAttachmentTag, "")

    private fun isHistory(name: String, text: String): Boolean =
        name == "group_chat" && historyPage.containsMatchIn(text)

    private fun excerpt(text: String): String {
        if (text.length <= LIMIT) return text
        val head = if (text[319].isHighSurrogate()) 319 else 320
        val tail = if (text[text.length - 160].isLowSurrogate()) 159 else 160
        return text.take(head) + "…〔结果节选〕…" + text.takeLast(tail)
    }

    private fun receipt(match: MatchResult, at: Long): String {
        val attrs = match.groupValues[2]
        val name = Markup.nameAttr.find(attrs)?.groupValues?.get(1).orEmpty()
        val status = Markup.statusAttr.find(attrs)?.groupValues?.get(1).orEmpty()
        val body = match.groupValues[3]
        val content = Markup.contentTag.find(body)?.groupValues?.get(1) ?: body
        val error = Markup.errorTag.find(content)?.groupValues?.get(1)
        // Don't embed the result of a previous history read into a new history read.
        val outcome = when {
            StudyAuthorNotes.privateResult(name, content) -> "创作手记已收起"
            error != null -> excerpt(error)
            isHistory(name, content) -> "已回查聊天记录，省略历史副本"
            else -> excerpt(content.trim())
        }
        return "〔历史结果 $name $status message_at=$at〕$outcome"
            .replace("<", "&lt;").replace(">", "&gt;")
    }

    /** Keep intervening prose verbatim. Explicit part=raw/tools still reads the original. */
    fun dialogue(text: String, at: Long): String {
        val clean = withoutAttachments(ChatUtils.stripOpenAiResponsesProtocolMarkup(
            ChatUtils.stripGeminiThoughtSignatureMeta(ChatUtils.removeThinkingContent(text))))
            .replace(Markup.toolSelfClosingTag, "").replace(Markup.toolResultSelfClosingTag, "")
        return Markup.toolOrToolResultBlock.replace(clean) { block ->
            if (Markup.isToolTagName(block.groupValues[1])) ""
            else Markup.toolResultTagWithAttrs.matchEntire(block.value)?.let { receipt(it, at) }.orEmpty()
        }.trim()
    }

    /** Only replace a complete saved exchange, including any provider replay metadata, as a unit. */
    fun fold(turns: List<PromptTurn>): List<PromptTurn> {
        val sources = turns.indices.filter { i ->
            val turn = turns[i]
            turn.metadata[SavedHistoryBudget.LOOKUP_CHAT] is String &&
                (turn.metadata[PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY] as? Long ?: 0L) > 0
        }.groupBy { i ->
            val meta = turns[i].metadata
            meta[SavedHistoryBudget.LOOKUP_CHAT] to meta[PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY] as Long
        }
        val edits = mutableMapOf<Int, PromptTurn?>()
        for ((key, indices) in sources) {
            if (indices.any { i ->
                    val t = turns[i]
                    (t.metadata[PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY] as? Long ?: 0L) <= 0 ||
                        CurrentRequestContext.isHostInstruction(t) || CurrentRequestContext.isHostOnly(t) ||
                        CurrentRequestContext.originalUserText(t) != null
                }) continue
            val calls = indices.filter { turns[it].kind == PromptTurnKind.TOOL_CALL }
            val results = indices.filter { turns[it].kind == PromptTurnKind.TOOL_RESULT }
            if (calls.isEmpty() || calls.size != results.size) continue
            val names = calls.mapNotNull { i -> Markup.toolCallPattern.matchEntire(turns[i].content)?.groupValues?.get(2) }
            val records = results.mapNotNull { i -> Markup.toolResultTagWithAttrs.matchEntire(turns[i].content) }
            val resultNames = records.mapNotNull { Markup.nameAttr.find(it.groupValues[2])?.groupValues?.get(1) }
            if (names.size != calls.size || names.sorted() != resultNames.sorted()) continue
            val receipts = records.map { receipt(it, key.second) }
            if (receipts.sumOf { it.length } >= (calls + results).sumOf { turns[it].content.length }) continue
            calls.forEach { edits[it] = null }
            results.forEachIndexed { n, i ->
                edits[i] = turns[i].copy(kind = PromptTurnKind.ASSISTANT, content = receipts[n], toolName = null)
            }
            for (i in indices) {
                val t = turns[i]
                if (t.kind != PromptTurnKind.ASSISTANT) continue
                val prose = Markup.removeOpenAiResponsesProtocolMeta(Markup.removeGeminiThoughtSignatureMeta(t.content))
                if (prose != t.content) edits[i] = t.copy(content = prose).takeIf { prose.isNotBlank() }
            }
        }
        if (edits.isEmpty()) return turns
        return turns.mapIndexedNotNull { i, t -> if (i in edits) edits[i] else t }
    }

    /** Only reuse an identical, successful page still present in this request. Keep native IDs. */
    fun deduplicatePages(turns: List<PromptTurn>, saved: Boolean = false): List<PromptTurn> {
        val seen = mutableSetOf<String>()
        // Keep the newest saved copy so eviction of older dialogue cannot remove it.
        // Within a live exchange the first response must remain intact.
        val ordered = if (saved) turns.asReversed() else turns
        val result = ordered.map { t ->
            if (t.kind != PromptTurnKind.TOOL_RESULT || !t.content.contains("group_chat")) return@map t
            if (saved != (PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY in t.metadata)) return@map t
            if (saved && ((t.metadata[PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY] as? Long ?: 0L) <= 0 ||
                    (t.metadata[PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY] as? Long ?: 0L) <= 0)) return@map t
            val view = Markup.toolResultTagWithAttrs.replace(t.content) { match ->
                val attrs = match.groupValues[2]
                if (Markup.statusAttr.find(attrs)?.groupValues?.get(1) != "success" ||
                    Markup.nameAttr.find(attrs)?.groupValues?.get(1) != "group_chat") return@replace match.value
                val body = requireNotNull(match.groups[3])
                val payload = Markup.contentTag.find(body.value)?.groups?.get(1) ?: return@replace match.value
                val page = payload.value.substringAfterIfReceipt()
                if (!isHistory("group_chat", page) || seen.add(page)) return@replace match.value
                val start = body.range.first - match.range.first + payload.range.first + payload.value.length - page.length
                match.value.replaceRange(start, start + page.length, "本轮上下文中已有相同的历史页，无需再查。")
            }
            if (view == t.content) t else t.copy(content = view)
        }
        return if (saved) result.asReversed() else result
    }

    private fun String.substringAfterIfReceipt() =
        if (startsWith("[操作回执 id=")) substringAfter('\n') else this
}
