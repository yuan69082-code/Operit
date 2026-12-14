package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import org.junit.Assert.*
import org.junit.Test

class SavedHistoryBudgetTest {
    private fun saved(kind: PromptTurnKind, at: Long, body: String, completed: Long = at + 1) =
        PromptTurn(kind, body, metadata = mapOf(
            PromptTurn.SOURCE_MESSAGE_AT_METADATA_KEY to at,
            SavedHistoryBudget.LOOKUP_CHAT to "chat-1") +
            if (kind == PromptTurnKind.USER) emptyMap() else
                mapOf(PromptTurn.SOURCE_COMPLETED_AT_METADATA_KEY to completed))

    private fun history(): List<PromptTurn> = buildList {
        add(PromptTurn(PromptTurnKind.SYSTEM, "规则与最新内部状态".repeat(80)))
        add(PromptTurn(PromptTurnKind.SUMMARY, "此前决定和未完话题"))
        for (n in 1L..8L) {
            add(saved(PromptTurnKind.USER, n * 100, "第${n}轮原话".repeat(180)))
            add(saved(PromptTurnKind.TOOL_CALL, n * 100 + 1, "大参数".repeat(1000)))
            add(saved(PromptTurnKind.TOOL_RESULT, n * 100 + 1, "已保存结果".repeat(2000)))
            add(saved(PromptTurnKind.ASSISTANT, n * 100 + 1, "完整回复"))
        }
        add(PromptTurn(PromptTurnKind.USER, "当前新消息"))
    }

    private fun project(turns: List<PromptTurn>, budget: Long = 35_000L) =
        SavedHistoryBudget.project(turns, turns.sumOf { it.content.length.toLong() }, budget) { it.length.toLong() }

    @Test fun totalBudgetIncludesFixedMaterialAndPreservesRecentRequestsAndSummary() {
        val original = history()
        val snapshot = original.toList()
        val result = project(original)
        assertTrue(result.sumOf { it.content.length.toLong() } <= 35_000L)
        assertTrue(result.containsAll(original.take(2)))
        assertTrue(result.containsAll(original.takeLast(9)))
        assertEquals(snapshot, original)
        assertTrue(result.any { it.content.contains("action=history") && it.content.contains("after=100") })
        assertTrue(result.any { it.content.contains("正常接话直接用现有上下文") && it.content.contains("不是新摘要") })
        assertFalse(result.any { it.content.contains("part=raw") || it.content.contains("先查 group_chat") })
    }

    @Test fun toolCallsAndResultsFromOneSavedMessageAreRemovedTogether() {
        val result = project(history())
        val calls = result.filter { it.kind == PromptTurnKind.TOOL_CALL }.map { it.metadata }
        val results = result.filter { it.kind == PromptTurnKind.TOOL_RESULT }.map { it.metadata }
        assertEquals(calls, results)
        assertEquals(2, calls.size)
    }

    @Test fun unpersistedAndUnfinishedToolProcessesStayCompleteEvenOverBudget() {
        val active = saved(PromptTurnKind.TOOL_RESULT, 50, "未完成的过程".repeat(2000), completed = 0)
        val unknown = PromptTurn(PromptTurnKind.TOOL_RESULT, "无原文入口".repeat(2000))
        val result = project(listOf(active, unknown) + history(), budget = 1)
        assertTrue(result.contains(active))
        assertTrue(result.contains(unknown))
        assertEquals("当前新消息", result.last().content)
    }

    @Test fun projectionIsStableAndCannotInventPermissionToReadOtherChats() {
        val once = project(history())
        assertEquals(once, project(once))
        val unavailable = history().map { it.copy(metadata = it.metadata - SavedHistoryBudget.LOOKUP_CHAT) }
        assertEquals(unavailable, project(unavailable))
        assertEquals(history(), project(history(), budget = 1_000_000))
    }

    @Test fun exactlyTwoSavedUserTurnsRemainIntactAcrossAnArbitrarilyLongTimeGap() {
        val old = saved(PromptTurnKind.USER, 1, "跨日未完问题".repeat(1000))
        val next = saved(PromptTurnKind.USER, 30 * 86_400_000L, "继续刚才的事")
        assertEquals(listOf(old, next), project(listOf(old, next), budget = 1))
    }
}
