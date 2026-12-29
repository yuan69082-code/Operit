package com.ai.assistance.operit.data.stats

import org.junit.Assert.*
import org.junit.Test

class ChatUsageReceiptTest {
    @Test fun sixOfSevenKeepLowerBoundAndOneMissingWithoutReportingARate() {
        val steps = List(7) { ChatUsageStep(100, 3, if (it == 3) null else 60, 0, true, true) }
        val value = ChatTurnUsage(steps)
        val usage = ChatUsageReceipt.decode(ChatUsageReceipt.encode(value), 700, 21, -1)!!
        assertEquals(steps, usage.steps)
        assertEquals(1, usage.steps.size - usage.readReports)
        assertEquals(360L, usage.reads)
        assertTrue(usage.exactInput)
        assertFalse(usage.exactReads)
        assertTrue(usage.exactWrites)
        assertEquals(-1L, usage.messageCache)
    }

    @Test fun estimatesNeverGiveAnExactDenominator() {
        val usage = ChatTurnUsage(listOf(ChatUsageStep(100, 10, 60, null, false, true)))
        assertEquals(60L, usage.reads)
        assertTrue(usage.exactReads)
        assertFalse(usage.exactInput)
        assertEquals(-1L, usage.messageCache)
        assertFalse(usage.exactWrites)
    }

    @Test fun oldChatOtherVariantAndDifferentTotalsDoNotShareAReceipt() {
        val key = ChatUsageReceipt.key("private", 101, 20, 4, 0)
        assertFalse(key.contains("private"))
        assertNotEquals(key, ChatUsageReceipt.key("other", 101, 20, 4, 0))
        assertNotEquals(key, ChatUsageReceipt.key("private", 102, 20, 4, 0))
        assertNotEquals(key, ChatUsageReceipt.key("private", 101, 20, 4, -1))
        assertNotEquals(key, ChatUsageReceipt.key("private", 101, 20, 5, 0))
    }

    @Test fun rejectsMalformedOrMismatchedReceipts() {
        for (raw in listOf("{", "[]", "[[1.1,2,0,0,true,true,false]]", "[[1,2,0,0,1,true,false]]",
            "[[1,2,-1,0,true,true,false]]", "[[1,2,0,-1,true,true,false]]", "[[1,2,9,0,true,true,false]]",
            "[[1,2,null,0,true,true,false]]", "[[1,2,0,0,true,true,0]]", "[[2,2,0,0,true,true,false]]")) {
            val expanded = raw.replace("]]", ",true,null,null]]")
            assertNull(raw, ChatUsageReceipt.decode(expanded, 1, 2, 0))
        }
        assertNotNull(ChatUsageReceipt.decode("[[1,2,0,0,true,true,false,true,1,0]]", 1, 2, 0))
        assertNull(ChatUsageReceipt.decode("[[1,2,0,0,true,true,false,false,1,0]]", 1, 2, 0))
        assertNull(ChatUsageReceipt.decode("[[1,2,0,0,true,true,false,true,2,0]]", 1, 2, 0))
        assertNull(ChatUsageReceipt.decode("[[1,2,0,0,true,true,false,true,1,1]]", 1, 2, 0))
        assertNull(ChatUsageReceipt.decode("[[1,2,0,0,true,true,false,true,1,0,6]]", 1, 2, 0))
        assertNull(ChatUsageReceipt.decode("[[1,2,0,0,false,false,false,true,1,0,2]]", 1, 2, -1))
        assertNotNull(ChatUsageReceipt.decode("[[1,2,0,0,false,false,false,true,1,0,3]]", 1, 2, -1))
    }

    @Test fun completedCorrectionsAreVisibleButFailedAttemptsStaySeparate() {
        val meter = ChatTurnMeter()
        meter.seed(100, 2, 30)
        val request = meter.begin(repair = true)
        request.reported(ProviderUsageSnapshot(totalInputTokens = 60, cachedInputTokens = 0,
            outputTokens = 5, source = "test"), 1)
        request.finalized(1)
        request.finish(200, 90)
        request.discard()
        val cancelled = meter.begin(repair = true)
        cancelled.update(400, 50)
        cancelled.discard()
        val usage = meter.snapshot(includeActive = true)
        val receipt = ChatUsageReceipt.decode(ChatUsageReceipt.encode(usage), 160, 7, 30)!!
        assertEquals(listOf(false, true), receipt.steps.map { it.repair })
        assertEquals(0L, receipt.steps.last().read)
    }

    @Test fun overflowDoesNotClaimOneHundredPercent() {
        val usage = ChatTurnUsage(List(2) { ChatUsageStep(Long.MAX_VALUE, 0, Long.MAX_VALUE, 0, true, true) })
        assertFalse(usage.exactInput)
        assertFalse(usage.exactReads)
        assertEquals(-1L, usage.messageCache)
    }
}
