package com.ai.assistance.operit.core.companion

import org.junit.Assert.*
import org.junit.Test

class WakeDecisionBoundaryTest {
    private val quiet = "<companion_quiet/>"
    private fun message(body: String) = "<companion_message>$body</companion_message>"

    @Test fun conflictingTopLevelDecisionsAreNeitherSentNorReportedAsQuiet() {
        val send = message("不应出现在诊断里的正文")
        for (raw in listOf(quiet + send, "$send\n<companion_note>想法</companion_note>\n$quiet",
            "I don't know $quiet and I won't $send")) {
            val result = WakeReply.parse(raw)
            assertTrue(result is WakeReply.Invalid)
            val reason = (result as WakeReply.Invalid).reason
            assertTrue(reason.contains("无法确认"))
            assertFalse(reason.contains("正文"))
            assertFalse(reason.contains("想法"))
        }
    }

    @Test fun toolAndPrivateMaterialNeverSpeakForTheSubject() {
        for (name in listOf("think", "thinking", "tool", "tool_result", "companion_note",
            "companion_open", "waking_note", "activity_note", "operit_state_report")) {
            val hidden = "<$name>" + message("引用中的内容") + quiet + "</$name>"
            assertSame(WakeReply.Quiet, WakeReply.parse(hidden + quiet))
            assertEquals(WakeReply.Message("原话"), WakeReply.parse(hidden + message("原话")))
            assertTrue(WakeReply.parse("<$name>" + message("未结束的材料")) is WakeReply.Invalid)
            assertTrue(WakeReply.parse("<companion_${hidden}message>拼接</companion_message>") is WakeReply.Invalid)
        }
    }

    @Test fun quotedExamplesAreNotCommandsAndBodyIsPreserved() {
        val example = message("例子")
        val examples = listOf("`$example`", "```xml\n$example\n```", "~~~\n$example\n~~~",
            "> $example", "“$example”", "“引用\n$example”", "「$example」", "\"$example\"", "\\$example")
        for (quoted in examples) {
            assertTrue(quoted, WakeReply.parse(quoted) is WakeReply.Invalid)
            assertSame(quoted, WakeReply.Quiet, WakeReply.parse("$quoted\n$quiet"))
        }
        val body = "她提到了 $quiet，正文中的 `$example` 和引用 “原话” 要保留"
        assertEquals(WakeReply.Message(body), WakeReply.parse(message(body)))
        for (ending in listOf("末尾有一个反引号 `", "朋友的消息\n> 下次见")) {
            assertEquals(WakeReply.Message(ending), WakeReply.parse(message(ending)))
        }
        assertEquals(WakeReply.Message("决定"), WakeReply.parse("`$quiet`" + message("决定")))
        assertTrue(WakeReply.parse("<companion_message>引用中的 $quiet") is WakeReply.Invalid)
    }
}
