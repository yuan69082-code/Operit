package com.ai.assistance.operit.core.chat

import org.junit.Assert.*
import org.junit.Test

class SummaryGainTest {
    @Test fun emptyResponsesNeverReplaceRealMessagesEvenIfTheyLookCheap() {
        for (text in listOf(null, "", " \t\n　")) {
            val verdict = SummaryGain.evaluate(text, 2000, 100)
            assertFalse(verdict.accepted)
            assertEquals("EMPTY", verdict.reason)
        }
    }

    @Test fun equalOrLongerReplacementIsNotACompression() {
        for (after in listOf(2000L, 2345L)) {
            val verdict = SummaryGain.evaluate("保留有效片段", 2000, after)
            assertFalse(verdict.accepted)
            assertFalse(verdict.lowGain)
            assertEquals(2000L - after, verdict.saved)
            assertEquals("NO_GAIN", verdict.reason)
        }
    }

    @Test fun gainIsMeasuredAgainstTheActualBudgetWithAStrictFivePercentBoundary() {
        val tiny = SummaryGain.evaluate("原话仍可回查", 2000, 1901)
        assertTrue(tiny.accepted)
        assertEquals(99L, tiny.saved)
        assertTrue(tiny.lowGain)
        assertEquals("LOW_GAIN", tiny.reason)
        val effective = SummaryGain.evaluate("原话仍可回查", 2000, 1900)
        assertTrue(effective.accepted)
        assertFalse(effective.lowGain)
        assertEquals("ACCEPTED", effective.reason)
    }

    @Test fun equalCappedWindowsCanHideARealSavingButNeitherSideMayGrow() {
        val useful = SummaryGain.evaluate("正文", 1000, 1000, 1500, 1300)
        assertTrue(useful.accepted)
        assertTrue(useful.beforeFolding)
        assertEquals(200L, useful.saved)
        assertFalse(SummaryGain.evaluate("正文", 900, 1000, 1500, 1300).accepted)
        assertFalse(SummaryGain.evaluate("正文", 1000, 900, 1500, 1500).accepted)
        assertFalse(SummaryGain.evaluate("正文", 1000, 900, 1500, 1550).accepted)
    }

    @Test fun unavailableEstimatesDoNotCountAsSavings() {
        for ((before, after) in listOf(0L to 0L, -1L to 5L, 900L to -1L, 900L to 0L)) {
            val verdict = SummaryGain.evaluate("有正文但没有可比较的测量", before, after)
            assertFalse(verdict.accepted)
            assertEquals("UNMEASURED", verdict.reason)
        }
    }

    @Test fun failedAttemptOnlyBlocksTheSameConversationAndSnapshot() {
        val chat = "test-compression-a"
        val other = "test-compression-b"
        try {
            SummaryGain.remember(chat, "attempt1")
            assertTrue(SummaryGain.blocked(chat, "attempt1"))
            assertFalse(SummaryGain.blocked(other, "attempt1"))
            assertFalse(SummaryGain.blocked(chat, "changed"))
            SummaryGain.remember(other, "attempt1")
            SummaryGain.clear(chat)
            assertFalse(SummaryGain.blocked(chat, "attempt1"))
            assertTrue(SummaryGain.blocked(other, "attempt1"))
        } finally {
            SummaryGain.clear(chat)
            SummaryGain.clear(other)
        }
    }
}
