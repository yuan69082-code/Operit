package com.ai.assistance.operit.util

/** Voice messages keep their audio and text together. Only their projections differ. */
object VoiceCallMessageText {
    const val DIRECT = "[用户语音条 · 原声直传]"
    const val DIRECT_CALL = "[语音通话 · 原声直传]"
    const val ASSISTANT_NOTE = "【我发送的语音条】"
    const val ASSISTANT_TRANSCRIPT = "[助手语音条文字记录]"
    private val stateReport = Regex("""<operit_state_report>[\s\S]*?</operit_state_report>""")
    private const val WORDS = "【原话】"
    private const val NOTE = "[语音条转写]"
    private val recordingName = Regex("""voice-\d+\.wav""")

    fun isDirectNote(text: String) = text == DIRECT || text.startsWith("$DIRECT\n$WORDS")

    fun withTranscript(original: String, words: String?, call: Boolean): String {
        val marker = if (call) DIRECT_CALL else DIRECT
        if (words.isNullOrBlank() || !original.contains(marker)) return original
        return original.replaceFirst(marker, direct(words, call))
    }

    fun direct(words: String, call: Boolean): String {
        val plain = words.trim().replace('<', '＜').replace('>', '＞')
            .replace('【', '〔').replace('】', '〕').replace(Regex("""\s+"""), " ")
        require(plain.isNotBlank()) { "原声转写为空" }
        return (if (call) DIRECT_CALL else DIRECT) + "\n$WORDS" + plain
    }

    data class Recording(val path: String, val bytes: Long, val transcript: String)

    fun recording(content: String): Recording? {
        val text = content.trimStart()
        if (!text.startsWith(DIRECT) && !text.startsWith(NOTE)) return null
        val attachment = ChatMarkupRegex.attachmentDataTag.find(text) ?: return null
        val fields = attachment.groupValues
        if (fields[3] != "audio/wav" || !recordingName.matches(fields[2])) return null
        return Recording(fields[1], fields[4].toLongOrNull() ?: 0, words(text))
    }

    private fun words(text: String): String {
        val body = text.substringBefore("<attachment").substringBefore("<link")
            .substringBefore(LOCAL_ANALYSIS_FAILED_NOTICE).substringAfter(WORDS, "")
        return body.substring(0, analysisSection.find(body)?.range?.first ?: body.length).trim()
    }

    fun forSummary(sender: String, content: String): String {
        if (sender == "ai") return assistantHistory(content)
        if (sender != "user") return content
        val text = content.trimStart()
        return when {
            text.startsWith(DIRECT_CALL) -> "[语音通话]\n" + words(text).ifEmpty { "（无已确认的转写）" }
            text.startsWith(DIRECT) || text.startsWith("$NOTE $WORDS") || text.startsWith("$NOTE\n$WORDS") ->
                "[用户语音条]\n" + words(text).ifEmpty { "（无已确认的转写）" }
            else -> content
        }
    }

    internal data class AssistantNote(val tools: String, val speech: String)

    private val toolBlocks = listOf(ChatMarkupRegex.toolSelfClosingTag,
        ChatMarkupRegex.toolResultSelfClosingTag, ChatMarkupRegex.toolOrToolResultBlock)
    private val privateBlocks = listOf(ChatMarkupRegex.thinkSelfClosingTag, ChatMarkupRegex.thinkTag,
        ChatMarkupRegex.searchSelfClosingTag, ChatMarkupRegex.searchTag,
        ChatMarkupRegex.statusSelfClosingTag, ChatMarkupRegex.statusTag, stateReport)

    /** Consume whole blocks only. A command quoted inside a tool, report or thought is never a note. */
    internal fun assistantNote(content: String): AssistantNote? {
        if (!content.contains(ASSISTANT_NOTE)) return null
        var start = 0
        val prefix = StringBuilder()
        var hasTools = false
        while (start < content.length) {
            if (content[start].isWhitespace()) {
                start++
                continue
            }
            if (content[start] != '<') break
            val tool = toolBlocks.firstNotNullOfOrNull { it.matchAt(content, start) }
            val block = tool ?: ChatMarkupRegex.metaTag.matchAt(content, start)
            if (block != null) {
                if (tool != null) hasTools = true
                if (prefix.isNotEmpty()) prefix.append('\n')
                prefix.append(block.value)
                start = block.range.last + 1
            } else {
                val hidden = privateBlocks.firstNotNullOfOrNull { it.matchAt(content, start) } ?: return null
                start = hidden.range.last + 1
            }
        }
        if (!content.startsWith(ASSISTANT_NOTE, start)) return null
        val words = ChatMarkupRegex.structuredReply(content.substring(start + ASSISTANT_NOTE.length))
            .replace(ChatMarkupRegex.statusSelfClosingTag, "")
            .replace(ChatMarkupRegex.statusTag, "")
            .replace(stateReport, "").trim()
        if ('<' in words || ASSISTANT_NOTE in words || ASSISTANT_TRANSCRIPT in words ||
            SpeechCueText.clean(words).isBlank()) return null
        return AssistantNote(if (hasTools) prefix.toString() else "", words)
    }

    fun assistantSpeech(content: String): String? = assistantNote(content)?.speech

    /** A transcript is read-only context. Keep the actual tool calls and receipts in this turn. */
    fun assistantHistory(content: String): String {
        val note = assistantNote(content) ?: return content
        val prefix = if (note.tools.isEmpty()) "" else note.tools + "\n"
        return prefix + ASSISTANT_TRANSCRIPT + "\n" + SpeechCueText.clean(note.speech).trim()
    }

    const val LOCAL_ANALYSIS_FAILED_NOTICE = "\n[本地声学分析失败：用户选择直接发送，仅提供原模型转写及原有声音分析。]"
    private val analysisSection = Regex("""【(?:疑似听词|声音|停顿|语气|语调|情绪变化|情绪走向|环境音|环境|说话者|声源判断|旁人声音|说话片段|言外之意|语音文件)】""")
    private val media = Regex("""<link\s+type=["'](?:image|video|audio)["'][^>]*>[\s\S]*?</link>""")

    fun forDisplay(content: String): String {
        val text = content.trimStart()
        if (text.startsWith(DIRECT_CALL)) return "[语音通话]\n" + words(text).ifEmpty { "已发送原声" }
        if (text.startsWith(DIRECT)) {
            return com.ai.assistance.operit.data.sync.SentMedia.withoutLocalLinks(text)
                .replaceFirst(DIRECT, "[语音条 · 原声]").replaceFirst(WORDS, "")
        }
        if (text.startsWith("[语音通话打字]")) {
            val body = text.removePrefix("[语音通话打字]").replace(media, "").trim()
            return "[语音通话 · 打字]\n$body"
        }
        if (text.startsWith("[语音条转写]")) {
            val original = ChatMarkupRegex.attachmentDataTag.findAll(text).lastOrNull {
                it.groupValues[2].matches(Regex("""voice-\d+\.wav""")) && it.groupValues[3] == "audio/wav" &&
                    it.range.last == text.trimEnd().lastIndex
            }
            val failed = text.contains(LOCAL_ANALYSIS_FAILED_NOTICE)
            val display = forDisplay(text.substringBeforeLast("\n【语音文件】").replace(LOCAL_ANALYSIS_FAILED_NOTICE, "").replaceFirst("[语音条转写]", "[语音通话转写]"))
                .replaceFirst("[语音通话]", "[语音条]")
            val visible = if (display.trim() == "[语音条]") "[语音条] 录到声音，未确认原话" else display
            val label = if (failed) "$visible\n[本地声学分析失败]" else visible
            return if (original == null) label else label + "\n" + original.value
        }
        if (text.startsWith("[语音通话转写]")) {
            val body = text.removePrefix("[语音通话转写]").trim()
            val original = if (body.startsWith("【原话】")) body.removePrefix("【原话】").trim() else body
            val end = analysisSection.find(original)?.range?.first ?: original.length
            return "[语音通话]\n" + original.substring(0, end).replace(media, "").trim()
        }
        if (text.startsWith("[语音通话音频")) {
            return if (text.contains("转写失败")) "[语音通话]\n转写失败，录音已保存" else "[语音通话]\n已发送语音"
        }
        if (text.startsWith("[通话事件]")) return "[语音通话]\n已接通"
        return com.ai.assistance.operit.data.sync.SentMedia.withoutLocalLinks(content)
    }
}
