package com.ai.assistance.operit.core.companion

import org.junit.Assert.*
import org.junit.Test

class WakeReplyTest {
    private fun message(text: String) = "<companion_message>$text</companion_message>"

    @Test fun privateAndToolTextCannotSubstituteForADecision() {
        val hidden = "<tool_result><companion_quiet/></tool_result>" +
            "<companion_note>" + message("私人记录") + "</companion_note>" +
            "<think>" + message("思考内容") + "</think>"
        assertTrue(WakeReply.parse(hidden) is WakeReply.Invalid)
        assertSame(WakeReply.Quiet, WakeReply.parse(hidden + "<companion_quiet/>"))
        assertEquals(WakeReply.Message("公开消息"), WakeReply.parse(hidden + message(" 公开消息 ")))
    }

    @Test fun duplicateBlankAndOversizedMessagesAreRejected() {
        assertTrue(WakeReply.parse(message("一") + message("二")) is WakeReply.Invalid)
        assertTrue(WakeReply.parse(message("  ")) is WakeReply.Invalid)
        assertTrue(WakeReply.parse(message("a".repeat(4001))) is WakeReply.Invalid)
        assertEquals(WakeReply.Message("a".repeat(4000)), WakeReply.parse(message("a".repeat(4000))))
    }
}
