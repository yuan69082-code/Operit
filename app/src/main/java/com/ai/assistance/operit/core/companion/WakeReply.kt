package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.util.ChatUtils

/** Only an explicit decision may produce a message or count as a quiet wake. */
internal sealed interface WakeReply {
    object Quiet : WakeReply
    data class Message(val text: String) : WakeReply
    data class Invalid(val reason: String) : WakeReply

    companion object {
        fun parse(raw: String): WakeReply {
            val cleaned = ChatUtils.removeThinkingContent(raw)
                .replace(Regex("<tool(?:_result)?\\b[\\s\\S]*?</tool(?:_result)?>"), "")
                .replace(Regex("<companion_note>[\\s\\S]*?</companion_note>"), "")
                .replace(Regex("<companion_open>[\\s\\S]*?</companion_open>"), "")
            val messages = Regex("<companion_message>([\\s\\S]*?)</companion_message>").findAll(cleaned).toList()
            if (messages.isEmpty()) {
                return if (cleaned.contains("<companion_quiet/>")) Quiet
                else Invalid("没有明确的主动消息或安静决定")
            }
            if (messages.size != 1) return Invalid("主动消息格式不明确")
            val text = messages.single().groupValues[1].trim()
            if (text.isBlank() || text.length > 4000) return Invalid("主动消息为空或过长")
            return Message(text)
        }
    }
}
