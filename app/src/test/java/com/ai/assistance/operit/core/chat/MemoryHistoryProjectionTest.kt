package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import org.junit.Assert.*
import org.junit.Test

class MemoryHistoryProjectionTest {
    private val daily = mapOf(SavedHistoryBudget.DAILY to true, SavedHistoryBudget.ORDINARY to true,
        SavedHistoryBudget.LOOKUP_CHAT to "chat")
    private fun user(at: Long, text: String) = PromptTurn(PromptTurnKind.USER, text,
        metadata = daily + (PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY to at))

    @Test fun managedChatOnlyDropsEarlierAutoCopiesAndLeavesUserAttachmentsAlone() {
        val auto = """<attachment id="message_insert_extra_bundle_5">【相关记忆】
            [[operit-memory:milk:1]]上次的记忆[[/operit-memory]]</attachment>"""
        val manual = """<attachment id="file_1">我的附件</attachment>"""
        val original = user(1, "早上好$manual$auto")
        val latest = user(2, "后来呢$auto")
        val result = CurrentPerceptionContext.retainLatest(listOf(original, latest))
        assertEquals("早上好$manual", result.first().content)
        assertEquals(latest, result.last())
        assertTrue(original.content.contains("上次的记忆"))
    }

    @Test fun receiptsKeepTheExactLookupRouteWithoutReplayingMemoryText() {
        val result = PromptTurn(PromptTurnKind.TOOL_RESULT,
            """<tool_result_aB9 name="companion_memory" status="success" call_id="call-1"><content>${"当时的理解".repeat(160)}</content></tool_result_aB9>""",
            toolName = "companion_memory", metadata = daily + mapOf(PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY to 123L,
                PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY to 125L))
        val failed = result.copy(content = result.content.replace("success", "error"))
        val live = result.copy(metadata = emptyMap())
        val full = listOf(result, failed, live)
        assertEquals(full, HistoricalToolResultContext.compact(full, "chat"))
        val projected = HistoricalToolResultContext.compact(full, "chat", true)
        assertTrue(projected.first().content.contains("message_at=123 part=tools"))
        assertTrue(projected.first().content.contains("call-1"))
        assertFalse(projected.first().content.contains("当时的理解"))
        assertEquals(full.drop(1), projected.drop(1))
    }

    @Test fun ordinaryChatKeepsAllProseBelowTheConfiguredWindowThreshold() = kotlinx.coroutines.runBlocking {
        val turns = (1L..4L).map { user(it, "$it".repeat(10000)) }
        val projection = SavedHistoryBudget.bound(turns, 65000L, { it.length.toLong() }) { 46000L }
        assertSame(turns, projection.turns)
        assertEquals(46000L, projection.measured)
        assertEquals(46000L, projection.beforeTextRemoval)
    }

    @Test fun summaryBudgetRetainsAReadRoute() {
        val turn = PromptTurn(PromptTurnKind.SUMMARY, "谈过的事情。".repeat(1800), metadata = daily)
        val view = SegmentedSummary.promptTurns(listOf(turn)).single()
        assertTrue(view.content.length <= 1480)
        assertTrue(view.content.contains("history_message"))
        assertTrue(turn.content.length > view.content.length)
    }
}
