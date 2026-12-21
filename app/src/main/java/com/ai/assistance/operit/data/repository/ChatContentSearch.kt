package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.core.group.GroupGamePrivacy
import com.ai.assistance.operit.core.group.GroupTurnPolicy
import com.ai.assistance.operit.data.dao.ChatSearchCandidate
import com.ai.assistance.operit.data.dao.MessageDao
import com.ai.assistance.operit.data.dao.SEARCH_CHUNK_SIZE
import com.ai.assistance.operit.data.model.ChatContentMatch
import com.ai.assistance.operit.data.model.ChatLocatorTarget
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.SpeechCueText
import com.ai.assistance.operit.util.VoiceCallMessageText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Both screens match and show the same body. A hit in stored protocol text alone is never a result. */
internal class ChatContentSearch(private val dao: MessageDao) {
    private val timeline = compareBy<ChatMessageLocatorPreview>({ it.timestamp }, { it.timestampOccurrence })

    suspend fun inChat(chatId: String, query: String): List<ChatMessageLocatorPreview> {
        val hits = mutableListOf<ChatMessageLocatorPreview>()
        forEachMatch(chatId, query) { _, preview -> hits.add(preview) }
        hits.sortWith(timeline)
        return hits
    }

    suspend fun acrossChats(query: String): Map<String, ChatContentMatch> {
        val hits = mutableMapOf<String, ChatContentMatch>()
        forEachMatch(null, query) { id, preview ->
            val previous = hits[id]
            val latest = if (previous != null && timeline.compare(previous.preview, preview) > 0)
                previous.preview else preview
            hits[id] = ChatContentMatch((previous?.count ?: 0) + 1, latest)
        }
        return hits
    }

    private suspend fun forEachMatch(
        chatId: String?,
        query: String,
        accept: (String, ChatMessageLocatorPreview) -> Unit,
    ) {
        val phrase = normalize(query)
        if (phrase.isEmpty()) return
        // A phrase may span line breaks. Prefilter on a literal token, verify the entire phrase below.
        val needle = phrase.split(' ').maxBy { it.length }
        var afterId = 0L
        while (true) {
            val rows = if (chatId == null) dao.searchAllChatCandidates(needle, afterId, PAGE_SIZE)
                else dao.searchChatCandidates(chatId, needle, afterId, PAGE_SIZE)
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                val raw = readBody(row) ?: continue
                val text = visibleText(row.sender, raw)
                val index = text.indexOf(phrase, ignoreCase = true)
                if (index < 0) continue
                val width = maxOf(72, phrase.length + 36)
                var start = (index - 18).coerceIn(0, (text.length - width).coerceAtLeast(0))
                var end = (start + width).coerceAtMost(text.length)
                if (start > 0 && text[start].isLowSurrogate()) start--
                if (end < text.length && text[end].isLowSurrogate()) end++
                accept(row.chatId, ChatMessageLocatorPreview(
                    messageIndex = row.messageIndex,
                    timestamp = row.timestamp,
                    sender = row.sender,
                    previewContent = text.substring(start, end),
                    contentLength = text.length,
                    displayMode = ChatMessageDisplayMode.NORMAL.name,
                    isFavorite = row.isFavorite,
                    timestampOccurrence = row.timestampOccurrence,
                    selectedVariantIndex = row.selectedVariantIndex,
                    timestampCount = row.timestampCount,
                    sourceHash = ChatLocatorTarget.sourceHash(raw),
                ))
            }
            if (rows.size < PAGE_SIZE) return
            afterId = rows.last().messageId
        }
    }

    // Check the whole candidate, including markup opened before the hit. SQLite offsets count
    // code points, not Kotlin chars. Never join fragments from different selected variants.
    private suspend fun readBody(row: ChatSearchCandidate): String? {
        if (row.characterCount <= SEARCH_CHUNK_SIZE) return row.content
        val body = StringBuilder(row.content)
        var start = SEARCH_CHUNK_SIZE + 1
        while (start <= row.characterCount) {
            val part = dao.searchContentChunk(row.messageId, row.selectedVariantIndex, start) ?: return null
            if (part.isEmpty()) return null
            body.append(part)
            start += SEARCH_CHUNK_SIZE
        }
        return body.toString()
    }

    private companion object {
        const val PAGE_SIZE = 32
        val spaces = Regex("""\s+""")
        fun normalize(text: String) = spaces.replace(text.trim(), " ")

        // An interrupted call may have no closing tag. A self-closing marker must leave the
        // following real reply intact. Quoted reply targets are searchable at their own address.
        val privateMarkup = Regex(
            """<(${ChatMarkupRegex.TOOL_TAG_NAME_REGEX_SOURCE}|${ChatMarkupRegex.TOOL_RESULT_TAG_NAME_REGEX_SOURCE}""" +
                """|think(?:ing)?|status|search|meta|memory|emotion|reply_to|attachment|workspace_attachment|link""" +
                """|operit_state(?:_report)?|operit_request_context|group_turn|proxy_sender)\b[^>]*?(?:/>|>.*?(?:</\1\s*>|\z))""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        fun visibleText(sender: String, raw: String): String {
            val body = if (sender == "user") {
                val spoken = VoiceCallMessageText.forSummary(sender, raw)
                if (spoken == raw) VoiceCallMessageText.forDisplay(raw) else spoken.substringAfter('\n')
            } else {
                val speech = VoiceCallMessageText.assistantSpeech(raw)
                if (speech != null) SpeechCueText.clean(speech) else raw
            }
            var text = if ('<' in body) privateMarkup.replace(body, " ") else body
            if (sender != "user") {
                text = GroupGamePrivacy.withoutInternalNotices(text)
                if ("历史发言来源" in text) text = GroupTurnPolicy.cleanLegacyPrefix(text)
            }
            return normalize(text)
        }
    }
}
