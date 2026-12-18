package com.ai.assistance.operit.util

/** Voice messages keep their audio and text together. Only their projections differ. */
object VoiceCallMessageText {
    const val DIRECT = "[用户语音条 · 原声直传]"
    const val DIRECT_CALL = "[语音通话 · 原声直传]"
    const val ASSISTANT_NOTE = "【我发送的语音条】"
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
        if (sender == "ai") return assistantSpeech(content)?.let { ASSISTANT_NOTE + "\n" + SpeechCueText.clean(it) } ?: content
        if (sender != "user") return content
        val text = content.trimStart()
        return when {
            text.startsWith(DIRECT_CALL) -> "[语音通话]\n" + words(text).ifEmpty { "（无已确认的转写）" }
            text.startsWith(DIRECT) || text.startsWith("$NOTE $WORDS") || text.startsWith("$NOTE\n$WORDS") ->
                "[用户语音条]\n" + words(text).ifEmpty { "（无已确认的转写）" }
            else -> content
        }
    }

    /** The assistant's own words stay in its turn, including across sync and summaries. */
    fun assistantSpeech(content: String): String? {
        if (!content.contains(ASSISTANT_NOTE)) return null
        val body = ChatUtils.removeThinkingContent(content)
            .replace(ChatMarkupRegex.statusTag, "").replace(ChatMarkupRegex.statusSelfClosingTag, "").trim()
        if (!body.startsWith(ASSISTANT_NOTE)) return null
        val words = body.removePrefix(ASSISTANT_NOTE).trim()
        return words.takeIf { it.isNotBlank() && !it.contains('<') && !it.contains(ASSISTANT_NOTE) }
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
