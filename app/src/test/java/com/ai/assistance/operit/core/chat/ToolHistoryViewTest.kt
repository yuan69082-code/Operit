package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.group.GroupContext
import com.ai.assistance.operit.data.model.ChatMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ToolHistoryViewTest {
    private val call = """<tool_ab name="wallet"><param name="query">隐藏参数</param></tool_ab>"""
    private val result = """<tool_result_cd name="wallet" status="success"><content>共3256元</content></tool_result_cd>"""
    private val raw = "我查一下$call$result。花的是这些。"
    private val meta = mapOf(SavedHistoryBudget.LOOKUP_CHAT to "chat",
        PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY to 100L,
        PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY to 110L)
    private val turns = listOf(
        PromptTurn(PromptTurnKind.ASSISTANT, "我查一下", metadata = meta),
        PromptTurn(PromptTurnKind.TOOL_CALL, call, metadata = meta),
        PromptTurn(PromptTurnKind.TOOL_RESULT, result, metadata = meta),
        PromptTurn(PromptTurnKind.ASSISTANT, "花的是这些。", metadata = meta)
    )

    @Test fun atThresholdMeasureAgainAndStopWhenToolsAloneFreeEnoughSpace() = runBlocking {
        var reads = 0
        val view = SavedHistoryBudget.bound(turns, 800L, { it.length.toLong() }) {
            reads++
            if (it === turns) 800L else 550L
        }
        assertEquals(2, reads)
        assertEquals(550L, view.measured)
        assertEquals(550L, view.beforeTextRemoval)
        assertEquals(turns.first(), view.turns.first())
        assertEquals(turns.last(), view.turns.last())
        assertTrue(view.turns.all { it.kind == PromptTurnKind.ASSISTANT })
        assertTrue(view.turns[1].content.contains("共3256元"))
        assertFalse(view.turns.any { "隐藏参数" in it.content })
        assertEquals(call, turns[1].content)
        assertSame(view.turns, ToolHistoryView.fold(view.turns))
    }

    @Test fun belowThresholdAndLiveOrUnmatchedToolsStayWhole() = runBlocking {
        val view = SavedHistoryBudget.bound(turns, 800L, { it.length.toLong() }) { 799L }
        assertSame(turns, view.turns)
        for (m in listOf(emptyMap(), meta - SavedHistoryBudget.LOOKUP_CHAT,
            meta + (PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY to 0L))) {
            val source = turns.map { it.copy(metadata = m) }
            assertSame(source, ToolHistoryView.fold(source))
        }
        val unmatched = turns - turns[2]
        assertSame(unmatched, ToolHistoryView.fold(unmatched))
        val live = turns.map { it.copy(metadata = emptyMap()) }
        assertEquals(live, ToolHistoryView.fold(turns + live).takeLast(live.size))
    }

    @Test fun stillOverThresholdPreservesPressureAndRecentText() = runBlocking {
        val users = (1L..4).map { at -> PromptTurn(PromptTurnKind.USER, "原话$at".repeat(200),
            metadata = mapOf(SavedHistoryBudget.LOOKUP_CHAT to "chat",
                PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY to at)) }
        val original = users + turns
        val view = SavedHistoryBudget.bound(original, 2500L, { it.length.toLong() }) {
            if (it === original) 4000L else 3100L
        }
        assertEquals(3100L, view.beforeTextRemoval)
        assertNull(view.measured)
        assertTrue(view.turns.first().content.contains("已知内容不重复查"))
        assertTrue(view.turns.containsAll(users.takeLast(2)))
        assertTrue(view.turns.any { it.content.contains("共3256元") })
    }

    @Test fun privateLookupKeepsProseAndReceiptsWithoutParametersAttachmentsOrNestedHistory() {
        val embedded = """<tool_result name="group_chat" status="success"><content>{"chat_id":"x","messages":[{"text":"旧副本"}]}</content></tool_result>"""
        val message = ChatMessage("ai", raw + embedded + """<attachment id="x">附件副本</attachment>""",
            timestamp = 100L, completedAt = 110L)
        val text = GroupContext.historyText(message, false, "dialogue")
        for (word in listOf("我查一下", "共3256元", "花的是这些。")) assertTrue(word in text)
        for (word in listOf("旧副本", "隐藏参数", "附件副本", "<tool")) assertFalse(word in text)
        assertEquals(message.content, GroupContext.historyText(message, false, "raw"))
        assertTrue("隐藏参数" in GroupContext.historyText(message, false, "tools"))
        assertFalse("共3256元" in GroupContext.historyText(message, false, "body"))
        assertTrue(runCatching { GroupContext.historyText(message, true, "dialogue") }.isFailure)
    }

    @Test fun longAndFailedReceiptsAreBoundedAndAttributed() {
        val error = result.replace("success", "error").replace("共3256元", "<error>金额无效</error>")
        val text = ToolHistoryView.dialogue("前文$error" + result.replace("共3256元", "a".repeat(10000)) + "后文", 99)
        assertTrue(text.startsWith("前文") && text.endsWith("后文"))
        assertTrue("金额无效" in text && "error" in text && "message_at=99" in text)
        assertTrue(text.length < 800 && "节选" in text)
    }

    @Test fun onlyIdenticalSuccessfulPagesInTheSameLiveRequestAreReused() {
        fun page(id: String, text: String) = PromptTurn(PromptTurnKind.TOOL_RESULT,
            """<tool_result_$id name="group_chat" status="success"><content>{"chat_id":"x","message_at":10,"text":"$text"}</content></tool_result_$id>""")
        val original = listOf(page("a", "旧内容"), page("b", "旧内容"), page("c", "已编辑"))
        val view = ToolHistoryView.deduplicatePages(original)
        assertEquals(original.first(), view.first())
        assertTrue("tool_result_b" in view[1].content && "无需再查" in view[1].content)
        assertFalse("旧内容" in view[1].content)
        assertEquals(original.last(), view.last())
        assertTrue("旧内容" in original[1].content)
        assertEquals(original[1], ToolHistoryView.deduplicatePages(original.drop(1)).first())
        val saved = original.map { it.copy(metadata = meta) }
        val privateView = HistoricalToolResultContext.compact(saved, "chat")
        assertTrue("无需再查" in privateView.first().content)
        assertEquals(saved.drop(1), privateView.drop(1))
    }

    @Test fun savedToolBytesAndMessageCountCannotForcePrivateSummaryBelowThreshold() {
        val chat = listOf(ChatMessage("user", "查账", timestamp = 1L),
            ChatMessage("ai", raw.replace("隐藏参数", "a".repeat(9000)), timestamp = 2L, completedAt = 3L))
        fun should(tokens: Long, privateChat: Boolean) =
            SummaryTriggerPolicy.shouldGenerateSummary(chat, tokens, 1000, 0.8, true, true, 1,
                measuredAfterTools = true, privateChat = privateChat)
        assertFalse(should(550, true))
        assertTrue(should(800, true))
        assertTrue(should(550, false))
        assertFalse(SummaryTriggerPolicy.shouldGenerateSummary(chat, 550, 1000, 0.8, true, true, 1,
            privateChat = true))
    }
}
