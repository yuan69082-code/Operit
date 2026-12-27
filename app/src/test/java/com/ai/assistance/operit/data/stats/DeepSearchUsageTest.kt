package com.ai.assistance.operit.data.stats

import org.junit.Assert.*
import org.junit.Test

class DeepSearchUsageTest {
    private fun step(read: Long?, estimate: Boolean = false) =
        ChatUsageStep(100, 10, read, null, !estimate, true)

    @Test fun missingReadRetainsTheOtherTwoWithoutACrossRequestRate() {
        val meter = ChatTurnMeter()
        for (read in listOf(60L, null, 60L)) meter.appendCompleted(ChatTurnUsage(listOf(step(read))))
        val value = meter.snapshot()
        assertEquals(300L, value.input)
        assertEquals(30L, value.output)
        assertEquals(120L, value.reads)
        assertEquals(2, value.readReports)
        assertEquals(3, value.steps.size)
        assertEquals(200L, value.coveredInput)
        assertEquals(220L, value.maxReads)
        assertEquals(-1L, value.messageCache)
        assertEquals(value.steps, ChatUsageReceipt.decode(ChatUsageReceipt.encode(value), 300, 30, -1)?.steps)
    }

    @Test fun zeroAndUnknownRemainSeparateAcrossToolsRepairsAndEstimates() {
        val meter = ChatTurnMeter()
        meter.appendCompleted(ChatTurnUsage(listOf(step(60), step(0), step(60))))
        assertEquals(120L, meter.snapshot().messageCache)
        val extra = step(null, true).copy(repair = true, write = 10, oneHourWrite = 2, toolInput = 20)
        meter.appendCompleted(ChatTurnUsage(listOf(extra)))
        meter.appendCompleted(ChatTurnUsage(emptyList()))
        val usage = meter.snapshot()
        assertEquals(4, usage.steps.size)
        assertEquals(3, usage.readReports)
        assertEquals(extra, usage.steps.last())
        assertNull(usage.maxReads)
        assertEquals(-1L, usage.messageCache)
    }

    @Test fun oldSumsAreNotOneConfirmedRequest() {
        val usage = ChatTurnMeter(legacyTotals = 300L to 30L).snapshot()
        assertTrue(usage.steps.isEmpty())
        assertEquals(300L, usage.input)
        assertEquals(30L, usage.output)
        assertFalse(usage.exactInput)
        assertEquals(-1L, usage.messageCache)
        assertEquals(0, usage.readReports)
    }
}
