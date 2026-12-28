package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.util.ChatUtils

/** Only an explicit decision may produce a message or count as a quiet wake. */
internal sealed interface WakeReply {
    object Quiet : WakeReply
    data class Message(val text: String) : WakeReply
    data class Invalid(val reason: String) : WakeReply

    // Neither private field belongs in generated diagnostics or a data-class toString().
    class Turn(val decision: WakeReply, val open: String?, val note: String?)

    companion object {
        private const val OPEN = "<companion_message>"
        private const val CLOSE = "</companion_message>"
        private const val QUIET = "<companion_quiet/>"
        private val privateTag = Regex(
            """<(/?)(tool_result|tool|companion_note|companion_open|activity_note|waking_note|operit_state_report|thinking|think|search|blockquote|quote|pre|code)(?=[\s/>])[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        private val quotes = mapOf('“' to '”', '‘' to '’', '「' to '」', '『' to '』',
            '«' to '»', '‹' to '›', '"' to '"', '\'' to '\'')
        private val quotedElements = setOf("blockquote", "quote", "pre", "code")
        private val noteSyntax = Regex("""(\x60+)[ \t]*<(?:companion_note|activity_note|waking_note)>[ \t]*\1(?!\x60)""")

        fun parse(raw: String): WakeReply = parseTurn(raw).decision

        fun parseTurn(raw: String): Turn {
            var quiet = false
            var message: String? = null
            var body: StringBuilder? = null
            var open: String? = null
            var note: String? = null
            var field: StringBuilder? = null
            var fieldStart = 0
            fun turn(decision: WakeReply) = Turn(decision, open, note)
            // A child close ends only that child. Text after it still belongs to
            // its parent, even if it contains an otherwise complete decision.
            val hidden = ArrayDeque<String>()
            val examples = ArrayDeque<String>()
            var literalEnd = 0
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                val visible = hidden.isEmpty()
                val literal = visible && i < literalEnd
                // An inline example containing only the opening marker has no
                // payload. Even one extra word must still go through redaction.
                if (visible && body != null && ch == '`' && raw.getOrNull(i - 1) != '`') {
                    val syntax = noteSyntax.matchAt(raw, i)
                    if (syntax != null && (!literal || syntax.range.last < literalEnd)) {
                        body.append(syntax.value)
                        i = syntax.range.last + 1
                        continue
                    }
                }
                val tag = if (ch == '<') privateTag.matchAt(raw, i) else null
                if (tag != null) {
                    val name = tag.groupValues[2].lowercase()
                    val closing = tag.groupValues[1] == "/"
                    if (visible && name in quotedElements) {
                        if (!literal) {
                            if (closing) {
                                if (examples.removeLastOrNull() != name) return turn(Invalid("引用边界不明确，未发送"))
                            } else if (!tag.value.endsWith("/>")) examples.addLast(name)
                        }
                        body?.append(tag.value)
                    } else if (closing) {
                        if (hidden.removeLastOrNull() != name) return turn(Invalid("私密材料边界不明确，未发送"))
                        if (hidden.isEmpty()) {
                            val text = field?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                            if (tag.value == "</companion_open>" && open == null) {
                                // Stripping nested material must not manufacture the clear command.
                                open = text?.takeUnless { it == "无" && raw.substring(fieldStart, i).trim() != "无" }
                            }
                            if (tag.value == "</companion_note>" && note == null) note = text
                            field = null
                        }
                    } else {
                        if (visible) body?.append(' ')
                        // Only a complete, top-level field can update private memory.
                        // Keep the first explicit value; nested materials have no say.
                        if (visible && body == null && examples.isEmpty() &&
                            (tag.value == "<companion_open>" || tag.value == "<companion_note>")) {
                            field = StringBuilder()
                            fieldStart = tag.range.last + 1
                        } else if (hidden.size == 1) field?.append(' ')
                        if (!tag.value.endsWith("/>")) hidden.addLast(name)
                    }
                    i = tag.range.last + 1
                    continue
                }
                if (visible && !literal && examples.isEmpty() && ch == '<') {
                    when {
                        raw.startsWith(OPEN, i) -> {
                            if (body != null || message != null) return turn(Invalid("主动消息格式不明确"))
                            body = StringBuilder()
                            i += OPEN.length
                            continue
                        }
                        body != null && raw.startsWith(CLOSE, i) -> {
                            message = ChatUtils.removeThinkingContent(body.toString())
                            body = null
                            i += CLOSE.length
                            continue
                        }
                        body == null && raw.startsWith(QUIET, i) -> {
                            quiet = true
                            i += QUIET.length
                            continue
                        }
                    }
                }
                val end = when {
                    literal -> i + 1
                    ch == '\\' -> minOf(i + 2, raw.length)
                    ch == '>' && visible && body == null && raw.linePrefixBlank(i) ->
                        raw.indexOfAny(charArrayOf('\r', '\n'), i).let { if (it < 0) raw.length else it }
                    ch == '`' || ch == '~' -> raw.codeEnd(i)
                    raw.opensQuote(i) -> raw.quoteEnd(i)
                    else -> i + 1
                }
                // Unfinished examples are never promoted. A single punctuation
                // mark in an actual message, on the other hand, is ordinary prose.
                if (end < 0 && body == null && visible) break
                if (visible && body != null) {
                    // Keep quoted decisions verbatim but still strip private
                    // payloads inside the quotation before saving the message.
                    if (end > i + 1) literalEnd = end
                    body.append(ch)
                    i++
                } else {
                    val next = if (end < 0) i + 1 else end
                    if (hidden.size == 1) field?.append(raw, i, next)
                    i = next
                }
            }
            return turn(when {
                body != null -> Invalid("主动消息未结束，无法确认本次决定，未发送")
                quiet && message != null -> Invalid("同时出现安静和主动消息，无法确认本次决定，未发送")
                quiet -> Quiet
                message == null -> Invalid("没有明确的主动消息或安静决定")
                message.isBlank() || message.length > 4000 -> Invalid("主动消息为空或过长")
                else -> Message(message)
            })
        }

        private fun String.opensQuote(i: Int): Boolean {
            if (this[i] !in quotes) return false
            val previous = getOrNull(i - 1) ?: return true
            if (this[i] == '\'' && (previous.latinLetter() || previous.isDigit())) return false
            return this[i] != '"' || !previous.isDigit()
        }

        private fun Char.latinLetter() = this in 'a'..'z' || this in 'A'..'Z'

        private fun String.quoteEnd(start: Int): Int {
            val ends = ArrayDeque<Char>()
            ends.addLast(quotes.getValue(this[start]))
            var i = start + 1
            while (i < length) {
                val ch = this[i]
                when {
                    ch == '\\' -> i += 2
                    ch == '`' || ch == '~' -> i = codeEnd(i).takeIf { it >= 0 } ?: (i + 1)
                    ch == ends.last() -> {
                        val contraction = (ch == '\'' || ch == '’') &&
                            this[i - 1].latinLetter() && getOrNull(i + 1)?.latinLetter() == true
                        if (!contraction) ends.removeLast()
                        if (ends.isEmpty()) return i + 1
                        i++
                    }
                    else -> {
                        if (opensQuote(i)) ends.addLast(quotes.getValue(ch))
                        i++
                    }
                }
            }
            return -1
        }

        private fun String.linePrefixBlank(offset: Int): Boolean {
            for (i in offset - 1 downTo 0) when (this[i]) {
                '\n', '\r' -> return true
                ' ', '\t' -> continue
                else -> return false
            }
            return true
        }

        // Use the delimiter width rules of ActivityNoteStream. Like the state
        // stream, a fenced block closes on a delimiter line, not a code example.
        private fun String.codeEnd(start: Int): Int {
            val ch = this[start]
            var i = start + 1
            while (i < length && this[i] == ch) i++
            val width = i - start
            if (ch == '~' && width < 3) return i
            val fence = width >= 3 && linePrefixBlank(start)
            var multiline = false
            while (i < length) {
                if (this[i] == '\n' || this[i] == '\r') multiline = true
                if (this[i] != ch) { i++; continue }
                val from = i
                while (i < length && this[i] == ch) i++
                if (fence && multiline) {
                    if (i - from < width || !linePrefixBlank(from)) continue
                    var tail = i
                    while (tail < length && (this[tail] == ' ' || this[tail] == '\t')) tail++
                    if (tail == length || this[tail] == '\r' || this[tail] == '\n') return i
                } else if (i - from == width) return i
            }
            return -1
        }
    }
}
