package com.ai.assistance.operit.core.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DailyMemoryTransferBatchTest {
    @Test fun continuousBacklogIsBoundedInsteadOfOneFragmentPerMinute() = runBlocking {
        var calls = 0
        val count = DailyMemoryTransferBatch.run(now = { 0L }) { calls++; true }
        assertEquals(32, count)
        assertEquals(32, calls)
    }

    @Test fun pauseOrLostWriterStopsBeforeAnotherFragment() = runBlocking {
        var calls = 0
        val count = DailyMemoryTransferBatch.run(now = { 0L }) { ++calls <= 3 }
        assertEquals(3, count)
        assertEquals(4, calls)
    }

    @Test fun timeBudgetFinishesTheCurrentDurableStepThenYields() = runBlocking {
        var clock = 0L
        var calls = 0
        val count = DailyMemoryTransferBatch.run(now = { clock }) {
            calls++
            clock += 20_000L
            true
        }
        assertEquals(1, count)
        assertEquals(1, calls)
    }

    @Test fun cancellationDoesNotTurnIntoAnAutomaticRetry() = runBlocking {
        var calls = 0
        try {
            DailyMemoryTransferBatch.run(now = { 0L }) { calls++; throw CancellationException("stop") }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertEquals(1, calls)
        }
    }
}
