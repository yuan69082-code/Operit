package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import org.junit.Assert.*
import org.junit.Test

class SurprisePrivacyTest {
    private val secret = "KEEP_THIS_PRIVATE"
    private val call = """<tool_a28 name="companion_surprise"><param name="details">$secret</param></tool_a28>"""

    @Test fun evenSingleCharacterChunksStayPrivate() {
        val stream = SurprisePrivacy.Display()
        val out = ("hello" + call + "world").map { stream.append(it.toString()) }.joinToString("") + stream.finish()
        assertTrue(out.startsWith("hello") && out.endsWith("world"))
        assertTrue(out.contains(SurprisePrivacy.NOTE))
        assertFalse(out.contains(secret))
        assertEquals(SurprisePrivacy.visible("hello" + call + "world"), out)
    }

    @Test fun repeatedAndInterruptedRequestsNeverDisplayBodies() {
        for (text in listOf(call + call, call.substringBefore("</param>"),
            "<tool name='proxy'>companion_surprise $secret</tool>",
            "<tool name=\"companion_life\">free_plan $secret surprise</tool>",
            "<tool name=\"companion_life\">free_edit_content $secret</tool>")) {
            assertFalse(SurprisePrivacy.visible(text).contains(secret))
        }
    }

    @Test fun providerRetryRestoresPendingTag() {
        val stream = SurprisePrivacy.Display()
        assertEquals("", stream.append("<to"))
        stream.savepoint("a")
        stream.append("ol name=\"companion_life\">")
        stream.rollback("a")
        assertEquals(SurprisePrivacy.visible(call), stream.append(call.drop(3)) + stream.finish())
    }

    @Test fun ordinaryContentRemainsUnchanged() {
        val text = "a < b <tool name=\"companion_life\">free_status</tool><tool name=\"abc\">hello</tool> end"
        assertEquals(text, SurprisePrivacy.visible(text))
        fun life(action: String, details: String) = AITool("companion_life", listOf(
            ToolParameter("action", action), ToolParameter("details", details)))
        assertFalse(SurprisePrivacy.privateRequest(life("free_status", "{}")))
        assertTrue(SurprisePrivacy.privateRequest(life("free_plan", """{"surprise":true}""")))
        assertTrue(SurprisePrivacy.privateRequest(life("free_edit_content", "{}")))
    }
}
