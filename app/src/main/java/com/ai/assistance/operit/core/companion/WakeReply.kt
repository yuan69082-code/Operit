package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.util.ChatUtils

/** Only an explicit decision may produce a message or count as a quiet wake. */
internal sealed interface WakeReply {
    object Quiet : WakeReply
    data class Message(val text: String) : WakeReply
    data class Invalid(val reason: String) : WakeReply

    companion object {
        private val privatePayload = Regex(
            """<(tool_result|tool|companion_note|companion_open|activity_note|waking_note|operit_state_report|thinking|think|search)\b[\s\S]*?(?:</\1>|\z)""",
            RegexOption.IGNORE_CASE
        )
        // Consume quotations as one token. Their control words do not speak for
        // this wake, and a quoted closing tag cannot truncate the public body.
        private const val QUOTED = """\\<|“[^”]*”|「[^」]*」|『[^』]*』|‘[^’]*’|"[^"]*"|(?<![a-zA-Z])'[^'\r\n]*'"""
        private const val CODE = """(\x60+|~{3,})[\s\S]*?"""
        private val decisions = Regex(
            """(?m)^[ \t]*>[^\r\n]*|$CODE(?:\1|\z)|$QUOTED|<companion_message>|<companion_quiet/>"""
        )
        // Inside a public body a Markdown block quote or a lone backtick may
        // legitimately end the text on the same line as the closing tag.
        private val body = Regex("""$CODE\1|$QUOTED|</?companion_message>""")

        fun parse(raw: String): WakeReply {
            // Keep a boundary where private material was removed: two fragments
            // separated by a tool result must never be joined into a command.
            val cleaned = raw.replace(privatePayload, " ")
            var quiet = false
            var message: String? = null
            var start = -1
            var next = 0
            while (next < cleaned.length) {
                val token = (if (start < 0) decisions else body).find(cleaned, next) ?: break
                next = token.range.last + 1
                when (token.value) {
                    "<companion_quiet/>" -> quiet = true
                    "<companion_message>" -> {
                        if (start >= 0 || message != null) return Invalid("主动消息格式不明确")
                        start = next
                    }
                    "</companion_message>" -> {
                        message = ChatUtils.removeThinkingContent(cleaned.substring(start, token.range.first))
                        start = -1
                    }
                }
            }
            if (start >= 0) return Invalid("主动消息未结束，无法确认本次决定，未发送")
            if (quiet && message != null) return Invalid("同时出现安静和主动消息，无法确认本次决定，未发送")
            if (quiet) return Quiet
            val text = message ?: return Invalid("没有明确的主动消息或安静决定")
            if (text.isBlank() || text.length > 4000) return Invalid("主动消息为空或过长")
            return Message(text)
        }
    }
}
