package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.data.model.ChatMessage
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ReviewedSummaryBatchesTest {
    @Test fun editingASourceOrChangingTheModelUnlocksAutomaticCompression() {
        val original = listOf(ChatMessage("user", "语音转写", timestamp = 100))
        val key = ReviewedSummaryBatches.snapshot(original, "model-a")
        assertEquals(key, ReviewedSummaryBatches.snapshot(original.map { it.copy() }, "model-a"))
        assertNotEquals(key, ReviewedSummaryBatches.snapshot(original, "model-b"))
        assertNotEquals(key, ReviewedSummaryBatches.snapshot(original.map { it.copy(content = "修正转写") }, "model-a"))
        assertNotEquals(key, ReviewedSummaryBatches.snapshot(original + original.first().copy(timestamp = 101), "model-a"))
    }

    @Test fun aRejectedSummaryIsEvictedOnlyForTheCorrectChat() = runTest {
        val keys = List(2) { UUID.randomUUID().toString() }
        keys.forEach { id ->
            ReviewedSummaryBatches.resolve(id, { "原稿" }, { "同一段摘要" }, { _, _, _ -> }, chat = id)
        }
        ReviewedSummaryBatches.discardRejected(keys.first(), "同一段摘要")
        assertNull(ReviewedSummaryBatches.approved(keys.first()))
        assertEquals("同一段摘要", ReviewedSummaryBatches.approved(keys.last()))
    }

    @Test fun requestCountersDoNotInvalidateCacheButModelEditsDo() {
        val config = com.ai.assistance.operit.data.model.ModelConfigData(id = "test", name = "test",
            apiKeyPool = listOf(com.ai.assistance.operit.data.model.ApiKeyInfo("a", "not-a-real-key")))
        val afterRequest = config.copy(currentKeyIndex = 1, apiKeyPool = config.apiKeyPool.map {
            it.copy(usageCount = 3, lastUsed = 12345, errorCount = 1)
        })
        assertEquals(ReviewedSummaryBatches.modelFingerprint(config), ReviewedSummaryBatches.modelFingerprint(afterRequest))
        assertNotEquals(ReviewedSummaryBatches.modelFingerprint(config), ReviewedSummaryBatches.modelFingerprint(config.copy(modelName = "different")))
    }

    @Test fun coldWindowsKeepEveryCharacterAndBoundSingleTurnsAndLargeTails() {
        val giant = "字".repeat(SummaryWindows.CHARS - 1) + "🐾" + "尾".repeat(2_178_772)
        val messages = listOf(ChatMessage("user", giant, 123)) + List(400) { ChatMessage("ai", "回复$it") }
        val windows = SummaryWindows.plan(messages)
        assertTrue(windows.all { it.size <= SummaryWindows.ROWS && it.sumOf { row -> row.content.length } <= SummaryWindows.CHARS })
        val rows = windows.flatten()
        assertTrue(rows.none { it.content.last().isHighSurrogate() })
        assertEquals(giant, rows.filter { it.timestamp == 123L }.joinToString("") { it.content })
        assertEquals(messages.drop(1), rows.filter { it.sender == "ai" })
    }

    @Test fun oversizedSavedToolDataIsExcerptedOnlyForTheSummary() {
        val raw = """前文<tool_result name="companion_memory" status="success"><content>${"a".repeat(100000)}</content></tool_result>后文"""
        val row = ChatMessage("ai", raw, timestamp = 100L, completedAt = 101L)
        val input = SummaryWindows.source(row, "chat", false).content
        assertTrue(input.startsWith("前文") && input.endsWith("后文") && input.contains("message_at=100"))
        assertTrue(input.length < 4096)
        assertEquals(raw, row.content)
    }

    private fun turn(index: Int) = listOf(ChatMessage("user", "问题$index", timestamp = index * 2L),
        ChatMessage("ai", "答".repeat(8000), timestamp = index * 2L + 1))

    @Test fun stablePrefixExcludesTwoRecentTurnsAndDoesNotChangeWithAppend() {
        val history = (1..5).flatMap(::turn)
        val prepared = ReviewedSummaryBatches.preparationPrefix(history)
        assertEquals((1..2).flatMap(::turn).map { it.content }, prepared.map { it.content })
        val oldBatches = ReviewedSummaryBatches.plan(history)
        val newBatches = ReviewedSummaryBatches.plan(history + turn(6))
        assertEquals(oldBatches.map { it.map { message -> message.content } }, newBatches.take(5).map { it.map { message -> message.content } })
    }

    @Test fun enormousSingleTurnIsNeverSilentlyTruncated() {
        val messages = listOf(ChatMessage("user", "原文".repeat(20000)), ChatMessage("ai", "收到"))
        assertEquals(messages, ReviewedSummaryBatches.plan(messages).single())
    }

    @Test fun approvedBatchIsReusedWithoutAnotherModelRequest() = runTest {
        val key = UUID.randomUUID().toString()
        var drafts = 0; var reviews = 0
        repeat(2) {
            assertEquals("approved", ReviewedSummaryBatches.resolve(key, { drafts++; "draft" }, { reviews++; "approved" }, { _, _, _ -> }))
        }
        assertEquals(1, drafts); assertEquals(1, reviews)
    }

    @Test fun disabledAiReviewSavesDraftWithoutCallingReviewerAndCachesIt() = runTest {
        val key = UUID.randomUUID().toString()
        var drafts = 0
        repeat(2) {
            assertEquals("draft", ReviewedSummaryBatches.resolve(key,
                draft = { drafts++; "draft" },
                review = { error("Disabled AI review must not send a request") },
                stage = { _, _, _ -> }, reviewEnabled = false))
        }
        assertEquals(1, drafts)
        assertEquals("draft", ReviewedSummaryBatches.approved(key, reviewEnabled = false))
        assertNull(ReviewedSummaryBatches.approved(key))
    }

    @Test fun enablingReviewNeverReusesAnUnreviewedCachedResult() = runTest {
        val key = UUID.randomUUID().toString()
        ReviewedSummaryBatches.resolve(key, { "unreviewed" }, { error("disabled") },
            { _, _, _ -> }, reviewEnabled = false)
        var reviews = 0
        val result = ReviewedSummaryBatches.resolve(key, { "draft for review" },
            { reviews++; "corrected" }, { _, _, _ -> })
        assertEquals("corrected", result)
        assertEquals(1, reviews)
        assertEquals("unreviewed", ReviewedSummaryBatches.approved(key, reviewEnabled = false))
    }

    @Test fun disabledReviewStillRejectsAnEmptyDraft() = runTest {
        val key = UUID.randomUUID().toString()
        try {
            ReviewedSummaryBatches.resolve(key, { "   " }, { error("disabled") },
                { _, _, _ -> }, reviewEnabled = false)
            fail("Empty draft must not replace the source")
        } catch (_: IllegalArgumentException) { }
        assertNull(ReviewedSummaryBatches.approved(key, reviewEnabled = false))
    }

    @Test fun cacheProbeWaitsForAnOngoingReviewButNeverTreatsDraftAsApproved() = runTest {
        val key = UUID.randomUUID().toString()
        assertNull(ReviewedSummaryBatches.approved(key))
        val decision = CompletableDeferred<String>()
        val preparation = async { ReviewedSummaryBatches.resolve(key, { "draft" }, { decision.await() }, { _, _, _ -> }) }
        runCurrent()
        val probe = async { ReviewedSummaryBatches.approved(key) }
        runCurrent()
        assertFalse(probe.isCompleted)
        decision.complete("reviewed")
        preparation.await()
        assertEquals("reviewed", probe.await())
    }

    @Test fun failedReviewRetainsDraftButNeverReturnsItAsApproved() = runTest {
        val key = UUID.randomUUID().toString()
        var drafts = 0
        try {
            ReviewedSummaryBatches.resolve(key, { drafts++; "draft" }, { error("timeout") }, { _, _, _ -> })
            fail("Unreviewed draft must not be returned")
        } catch (_: IllegalStateException) { }
        assertEquals("revised", ReviewedSummaryBatches.resolve(key, { drafts++; "wrong" }, { assertEquals("draft", it); "revised" }, { _, _, _ -> }))
        assertEquals(1, drafts)
    }

    @Test fun concurrentPreparationAndCompressionShareTheSameReview() = runTest {
        val key = UUID.randomUUID().toString()
        val decision = CompletableDeferred<String>()
        var reviews = 0
        val first = async { ReviewedSummaryBatches.resolve(key, { "draft" }, { reviews++; decision.await() }, { _, _, _ -> }) }
        runCurrent()
        val second = async { ReviewedSummaryBatches.resolve(key, { error("must reuse") }, { error("must reuse") }, { _, _, _ -> }) }
        runCurrent(); assertFalse(second.isCompleted)
        decision.complete("approved")
        assertEquals(first.await(), second.await()); assertEquals(1, reviews)
    }

    @Test fun onlyExactRepeatedToolResultsAreRemoved() {
        val tool = "<tool_result name=\"lookup\" status=\"success\"><content>证据</content></tool_result>"
        val input = "我记得她说：保留这句话。$tool\n$tool"
        val result = ReviewedSummaryBatches.deduplicateToolResults(input, mutableSetOf())
        assertTrue(result.contains("我记得她说：保留这句话。"))
        assertEquals(1, Regex("<content>证据</content>").findAll(result).count())
        assertTrue(result.contains("重复正文已省略"))
    }
}
