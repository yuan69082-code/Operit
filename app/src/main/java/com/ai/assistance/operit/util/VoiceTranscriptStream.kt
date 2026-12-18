package com.ai.assistance.operit.util

/** Strip the input caption before any public reply, tool, state report or TTS consumer sees it. */
internal class VoiceTranscriptStream(private val publish: suspend (String?) -> Unit) {
    companion object {
        const val INSTRUCTION = """本轮附有原声录音。先输出且只输出一次 <voice_transcript>前景说话人的逐字原话</voice_transcript>，然后正常回应录音。标签内只写本段原语言的原话，保留短回应、重复和语气词，不写音色分析、旁人、扬声器回声、身份推断或你的回答。听不清处不要编造，完全没有可确认的发言时标签留空。标签内禁用尖括号。此字段由客户端取走，不属于你的回复，正文不复述原话，其他回复格式和内部报告规则保持不变。"""
        private const val OPEN = "<voice_transcript>"
        private const val CLOSE = "</voice_transcript>"
        private val tags = listOf(OPEN, CLOSE, "<think>", "</think>", "<thinking>", "</thinking>")
        private const val MAX_CHARS = 64 * 1024
    }

    private data class Checkpoint(
        val probe: String, val length: Int, val inCaption: Boolean, val thinking: Boolean,
        val invalid: Boolean, val words: String?, val sequence: Long
    )
    private val checkpoints = mutableMapOf<String, Checkpoint>()
    private var sequence = 0L
    private var probe = ""
    private val caption = StringBuilder()
    private var inCaption = false
    private var thinking = false
    private var invalid = false
    private var words: String? = null

    fun savepoint(id: String) {
        checkpoints[id] = Checkpoint(probe, caption.length, inCaption, thinking, invalid, words, ++sequence)
    }

    suspend fun rollback(id: String) {
        val saved = checkpoints[id] ?: return
        checkpoints.entries.removeAll { it.value.sequence > saved.sequence }
        probe = saved.probe
        caption.setLength(saved.length)
        inCaption = saved.inCaption
        thinking = saved.thinking
        invalid = saved.invalid
        if (saved.words != words) {
            words = saved.words
            publish(words)
        }
    }

    suspend fun append(chunk: String): String {
        val output = StringBuilder()
        for (char in chunk) {
            if (char == '<' || probe.isNotEmpty()) {
                probe += char
                if (tags.any { it.startsWith(probe, ignoreCase = true) }) {
                    if (char != '>') continue
                    val tag = probe
                    probe = ""
                    when {
                        inCaption -> {
                            if (!tag.equals(CLOSE, true)) invalid = true
                            else {
                                inCaption = false
                                if (!invalid && words == null && caption.isNotBlank()) {
                                    words = caption.toString().trim()
                                    publish(words)
                                }
                            }
                        }
                        thinking -> {
                            if (tag.startsWith("</think", true)) thinking = false
                            output.append(tag)
                        }
                        tag.equals(OPEN, true) -> {
                            inCaption = true
                            invalid = words != null || caption.isNotEmpty()
                        }
                        !tag.equals(CLOSE, true) -> {
                            if (tag.startsWith("<think", true)) thinking = true
                            output.append(tag)
                        }
                    }
                    continue
                }
                // Unrelated markup must flow through unchanged, including adjacent '<'s.
                val next = if (char == '<') "<" else ""
                if (inCaption) invalid = true else output.append(probe.dropLast(next.length))
                probe = next
            } else if (!inCaption) output.append(char)
            else if (char == '>' || caption.length >= MAX_CHARS) invalid = true
            else if (!invalid) caption.append(char)
        }
        return output.toString()
    }

    // An interrupted private field must never be mistaken for a partial user utterance.
    fun finish(): String = if (inCaption || probe.startsWith("<voice", true) || probe.startsWith("</voice", true)) "" else probe
}
