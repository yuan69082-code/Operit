package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.data.model.ChatMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SummaryContinuityTest {
    private fun minimumTail(messages: List<ChatMessage>) =
        SummaryContextSlice.plan(messages, maxRetainedTurns = 2)

    @Test fun shortRecentDiscussionSurvivesCompressionBeyondTwoTurns() {
        val history = (1..12).flatMap(::turn)
        val slice = requireNotNull(SummaryContextSlice.plan(history))
        assertEquals((5..12).flatMap(::turn), slice.retained)
        assertEquals(history, slice.source + slice.retained)
    }

    @Test fun extraHistoryStopsAtBudgetWithoutSkippingInterveningTurns() {
        val history = (1..8).flatMap(::turn)
        val budget = (6..8).flatMap(::turn).sumOf { it.content.length.toLong() }
        val slice = requireNotNull(SummaryContextSlice.plan(history, retainedCharBudget = budget))
        assertEquals((6..8).flatMap(::turn), slice.retained)
        assertEquals(history, slice.source + slice.retained)
    }

    @Test fun oversizedLatestToolChainRemainsWhole() {
        val latest = turn(8) + ChatMessage("ai", "tool result ".repeat(2000), timestamp = 820)
        val history = (1..7).flatMap(::turn) + latest
        val slice = requireNotNull(SummaryContextSlice.plan(history, retainedCharBudget = 100))
        assertEquals(latest, slice.retained)
        assertEquals(history, slice.source + slice.retained)
    }

    @Test fun oversizedPenultimateTurnIsSummarizedInsteadOfIgnoringTheTailBudget() {
        val penultimate = turn(4) + ChatMessage("ai", "old tool result ".repeat(2000), timestamp = 420)
        val latest = turn(5)
        val history = (1..3).flatMap(::turn) + penultimate + latest
        val slice = requireNotNull(SummaryContextSlice.plan(history, retainedCharBudget = 100))
        assertEquals(latest, slice.retained)
        assertTrue(slice.source.containsAll(penultimate))
        assertEquals(history, slice.source + slice.retained)
    }

    private fun turn(index: Int) = listOf(
        ChatMessage("user", "user $index", timestamp = index * 100L),
        ChatMessage("ai", "answer $index", timestamp = index * 100L + 10)
    )

    @Test fun aPrivateReferenceKeepsOneContinuousTailWithoutRepeatingVoiceOrToolEvidence() {
        val rows = (1..12).flatMap(::turn).map { row ->
            when (row.timestamp) {
                310L -> row.copy(content = "[语音条] 红色围巾")
                410L -> row.copy(content = "<tool_result>已完成</tool_result>")
                1200L -> row.copy(content = """<reply_to sender="ai" timestamp="310">红色围巾</reply_to>在哪里？""")
                else -> row
            }
        }
        fun plan(source: List<ChatMessage>, privateChat: Boolean = true) =
            requireNotNull(SummaryContextSlice.plan(source, privateChat = privateChat))
        val slice = plan(rows)
        assertEquals(rows.drop(4), slice.retained)
        assertEquals(rows, slice.source + slice.retained)
        assertEquals(1, slice.retained.count { it.content.startsWith("[语音条]") })
        assertEquals(1, slice.retained.count { it.content.contains("tool_result") })
        assertEquals(16, plan(rows, false).retained.size)
        for (barrier in listOf(rows[7].copy(isVariantPreview = true),
                rows[7].copy(displayMode = com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER),
                rows[7].copy(content = "长".repeat(2049)))) {
            assertEquals(16, plan(rows.toMutableList().apply { set(7, barrier) }).retained.size)
        }
    }

    @Test fun favoritesCannotExpandBeyondTheLimitOrCrossTheSharedBudget() {
        fun history(at: Long) = (1..12).flatMap(::turn).map { it.copy(isFavorite = it.timestamp == at) }
        val nearby = history(410)
        val baseline = requireNotNull(SummaryContextSlice.plan(nearby))
        val cost = baseline.retained.sumOf { it.content.length.toLong() }
        assertEquals(18, requireNotNull(SummaryContextSlice.plan(nearby, privateChat = true)).retained.size)
        assertEquals(16, requireNotNull(SummaryContextSlice.plan(nearby, cost, privateChat = true)).retained.size)
        assertEquals(16, requireNotNull(SummaryContextSlice.plan(history(210), privateChat = true)).retained.size)
    }

    @Test fun previewIncludesAllLaterTurnsAndRefusesAnEditedSource() {
        val previous = (1..6).flatMap(::turn)
        val slice = requireNotNull(minimumTail(previous))
        val after = listOf(
            ChatMessage("user", "[语音条] 晚上想吃什么", timestamp = 701),
            ChatMessage("ai", "<tool_result>已查询</tool_result>面条", timestamp = 702),
            ChatMessage("user", "[语音条] 晚上想吃什么", timestamp = 703)
        )
        val marker = slice.completedSummary(ChatMessage("summary", "旧话题", timestamp = 400), 850)
        val current = previous + after
        val preview = requireNotNull(slice.preview(current, marker))
        assertEquals(listOf(marker) + slice.retained + after, preview)
        assertEquals(2, preview.count { it.content == after.first().content })
        assertNull(slice.preview(current.mapIndexed { i, m -> if (i == 0) m.copy(content = "更正第一句话") else m }, marker))
        assertNull(slice.preview(slice.source, marker))
    }

    @Test fun summaryKeepsTwoRecentWholeTurnsVerbatim() {
        val history = (1..5).flatMap(::turn)
        val slice = requireNotNull(minimumTail(history))
        assertEquals(history.take(6), slice.source)
        assertEquals(history.takeLast(4), slice.retained)
        assertEquals(history, slice.source + slice.retained)
        assertEquals(310L, slice.beforeTimestamp)
        assertEquals(400L, slice.afterTimestamp)
    }

    @Test fun completedToolChainAndPreviousConclusionRemainInNextContext() {
        val recent = listOf(
            ChatMessage("user", "逗你", timestamp = 300),
            ChatMessage("ai", "我知道，记账了。<tool name=\"use_package\"><param name=\"package_name\">ob</param></tool>", timestamp = 310),
            ChatMessage("ai", "<tool_result name=\"use_package\" status=\"success\">Using MCP server: ob</tool_result>", timestamp = 320),
            ChatMessage("ai", "<tool name=\"ob:hold\"><param name=\"value\">0.6</param></tool>", timestamp = 330),
            ChatMessage("ai", "<tool_result name=\"ob:hold\" status=\"success\">已完成</tool_result>记好了。", timestamp = 340)
        )
        val history = turn(1) + turn(2) + recent
        val slice = requireNotNull(minimumTail(history))
        val summary = ChatMessage("summary", "较早的约定", timestamp = slice.beforeTimestamp + 1)
        val nextUser = ChatMessage("user", "错了错了，和你聊，你要怎么聊", timestamp = 400)
        // Same active-history selector used by the model request. Covered messages disappear;
        // every retained response, tool result and next user input still appears exactly once.
        val nextContext = SummaryContextSlice.activeHistory(slice.source + summary + slice.retained + nextUser)
        assertEquals(listOf(summary) + slice.retained + nextUser, nextContext)
        recent.forEach { assertEquals(1, nextContext.count { m -> m == it }) }
    }

    @Test fun oldSummaryIsIncludedWhenPreparingTheNextOne() {
        val old = ChatMessage("summary", "上周的约定不能丢", timestamp = 50)
        val history = listOf(ChatMessage("ai", "已经被概括的旧话", timestamp = 10), old) + (1..4).flatMap(::turn)
        val slice = requireNotNull(minimumTail(history))
        assertEquals(old, slice.source.first())
        assertFalse(slice.source.any { it.timestamp == 10L })
        assertEquals(turn(3) + turn(4), slice.retained)
    }

    @Test fun shortHistoryKeepsAtLeastOneWholeTurn() {
        val slice = requireNotNull(minimumTail(turn(1) + turn(2)))
        assertEquals(turn(1), slice.source)
        assertEquals(turn(2), slice.retained)
        assertNull(minimumTail(turn(1)))
        assertNull(minimumTail(emptyList()))
    }

    @Test fun newUserInputStaysOutsideTheCompressedPrefix() {
        val pending = ChatMessage("user", "还没回答的问题", timestamp = 400)
        val slice = requireNotNull(minimumTail((1..3).flatMap(::turn) + pending))
        assertEquals(turn(3) + pending, slice.retained)
        assertFalse(slice.source.contains(pending))
    }

    @Test fun groupSpeakersAndToolFragmentsKeepTheirIdentityInRetainedTail() {
        val members = listOf(
            ChatMessage("user", "两位聊一聊", timestamp = 200),
            ChatMessage("ai", "A 的结论", timestamp = 210, roleName = "A"),
            ChatMessage("ai", "B 的回应", timestamp = 220, roleName = "B")
        )
        assertEquals(members, requireNotNull(minimumTail(turn(1) + members)).retained)
    }

    @Test fun reviewedSourceIsASnapshotNotMutableLiveMessages() {
        val history = (1..3).flatMap(::turn)
        val slice = requireNotNull(minimumTail(history))
        history.first().content = "改过的内容"
        assertEquals("user 1", slice.source.first().content)
        assertFalse(SummaryReview.canCommit(slice.source, history, slice.beforeTimestamp, slice.afterTimestamp))
    }

    @Test fun autonomousGroupRequestsCanCompressWithoutAnotherUserMessage() {
        val history = listOf(ChatMessage("user", "你们继续讨论", timestamp = 10)) +
            (1..4).flatMap { i -> listOf(
                ChatMessage("ai", "member $i tool call", timestamp = i * 100L, sentAt = i * 100L),
                ChatMessage("ai", "member $i tool result and reply", timestamp = i * 100L + 10, sentAt = i * 100L)
            ) }
        val slice = requireNotNull(minimumTail(history))
        assertEquals(history.take(5), slice.source)
        assertEquals(history.takeLast(4), slice.retained)
    }

    @Test fun fragmentedPrivateReplySharesOneRequestAndCannotBeSplitByCompression() {
        val latest = listOf(ChatMessage("user", "逗你", timestamp = 300)) + (1..4).map {
            ChatMessage("ai", "fragment $it", timestamp = 300L + it * 10, sentAt = 300)
        }
        val slice = requireNotNull(minimumTail(turn(1) + turn(2) + latest))
        assertEquals(turn(2) + latest, slice.retained)
    }

    @Test fun commitRejectsAMarkerThatWouldHideUnsummarizedMessages() {
        val slice = requireNotNull(minimumTail((1..4).flatMap(::turn)))
        assertTrue(SummaryReview.canCommit(slice.source, slice.source + slice.retained, slice.beforeTimestamp, slice.afterTimestamp))
        assertFalse(SummaryReview.canCommit(slice.source, slice.source + slice.retained, slice.retained.last().timestamp, null))
        assertFalse(SummaryReview.canCommit(slice.source, slice.source, slice.beforeTimestamp, slice.beforeTimestamp))
    }

    @Test fun queuedCompressionWaitsForToolReplyAndPersistenceAndCapturesFreshSource() = runTest {
        val gate = SummaryTurnGate()
        val tool = CompletableDeferred<Unit>()
        val persist = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val turn = async {
            events += "tool started"
            tool.await()
            events += "tool result"
            events += "final AI reply"
            persist.await()
            events += "saved"
        }
        val summary = async { gate.afterTurn("A", { turn.join() }) { events += "summary source read" } }
        runCurrent()
        assertTrue(gate.isReserved("A"))
        assertFalse(gate.startTurnIfAllowed("A") { fail("a new turn must wait for compression"); true })
        assertFalse(summary.isCompleted)
        tool.complete(Unit)
        runCurrent()
        assertFalse(summary.isCompleted)
        persist.complete(Unit)
        summary.await()
        assertEquals(listOf("tool started", "tool result", "final AI reply", "saved", "summary source read"), events)
        assertFalse(gate.isReserved("A"))
        assertTrue(gate.startTurnIfAllowed("A") { true })
    }

    @Test fun cancellingPendingCompressionDoesNotCancelTheToolOrCommitAnything() = runTest {
        val gate = SummaryTurnGate()
        val tool = CompletableDeferred<Unit>()
        val turn = async { tool.await() }
        var committed = false
        val summary = async { gate.afterTurn("A", { turn.join() }) { committed = true } }
        runCurrent()
        summary.cancelAndJoin()
        assertTrue(turn.isActive)
        assertFalse(committed)
        assertFalse(gate.isReserved("A"))
        tool.complete(Unit)
        turn.await()
    }

    @Test fun reservationLastsThroughReviewAndIsReleasedOnFailure() = runTest {
        val gate = SummaryTurnGate()
        val review = CompletableDeferred<Unit>()
        val summary = async {
            runCatching { gate.afterTurn("A", {}) { review.await(); error("review rejected") } }
        }
        runCurrent()
        assertTrue(gate.isReserved("A"))
        review.complete(Unit)
        assertTrue(summary.await().isFailure)
        assertFalse(gate.isReserved("A"))
    }

    @Test fun nextGroupMemberWaitsForCompressionWithoutBlockingAnotherChat() = runTest {
        val gate = SummaryTurnGate()
        val review = CompletableDeferred<Unit>()
        val summary = async { gate.afterTurn("group", {}) { review.await() } }
        runCurrent()
        val nextMember = async {
            gate.awaitAvailable("group")
            gate.startTurnIfAllowed("group") { true }
        }
        val otherChat = async { gate.awaitAvailable("private"); true }
        runCurrent()
        assertFalse(nextMember.isCompleted)
        assertTrue(otherChat.await())
        review.complete(Unit)
        summary.await()
        assertTrue(nextMember.await())
    }

    @Test fun repeatedTriggerCannotStartASecondCompressionButOtherChatsAreIndependent() = runTest {
        val gate = SummaryTurnGate()
        val turn = CompletableDeferred<Unit>()
        val first = async { gate.afterTurn("A", { turn.await() }) { "A" } }
        runCurrent()
        val duplicate = runCatching { gate.afterTurn("A", {}) { fail("duplicate commit") } }
        assertTrue(duplicate.isFailure)
        assertTrue(gate.isReserved("A"))
        assertEquals("B", gate.afterTurn("B", {}) { "B" })
        turn.complete(Unit)
        assertEquals("A", first.await())
    }

    private fun quietWake(index: Int) = ChatMessage(
        sender = "user",
        content = "我决定继续读这篇材料，因为还有一个问题没弄明白。第 $index 次。",
        timestamp = index * 100L,
        displayMode = com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER
    )

    @Test fun quietWakesCanCompressWithoutAnyNewHumanOrVisibleAssistantMessage() {
        val wakes = (1..6).map(::quietWake)
        val slice = requireNotNull(minimumTail(wakes))
        assertEquals(wakes.take(4), slice.source)
        assertEquals(wakes.takeLast(2), slice.retained)
        assertEquals(wakes, slice.source + slice.retained)
    }

    @Test fun repeatedQuietWakeCompressionKeepsPriorSummaryAndRecentChoices() {
        val summary = ChatMessage("summary", "我选择了先研究这个问题，因为资料中仍有矛盾。", timestamp = 50)
        val wakes = (1..5).map(::quietWake)
        val slice = requireNotNull(minimumTail(listOf(summary) + wakes))
        assertEquals(summary, slice.source.first())
        assertEquals(listOf(summary) + wakes.take(3), slice.source)
        assertEquals(wakes.takeLast(2), slice.retained)
        assertTrue(slice.retained.all { it.content.contains("因为还有一个问题没弄明白") })
    }

    @Test fun ordinaryUnansweredHumanMessagesStillCannotBeCompressed() {
        val unanswered = (1..5).map { ChatMessage("user", "human $it", timestamp = it * 100L) }
        assertNull(minimumTail(unanswered))
    }

    @Test fun quietWakeFollowedBySpokenReplyStaysInTheSameRetainedTurn() {
        val wakes = (1..5).map(::quietWake)
        val reply = ChatMessage("ai", "我找到了一条线索，想和你说说。", timestamp = 510)
        val slice = requireNotNull(minimumTail(wakes + reply))
        assertEquals(wakes.take(3), slice.source)
        assertEquals(wakes.takeLast(2) + reply, slice.retained)
    }
}
