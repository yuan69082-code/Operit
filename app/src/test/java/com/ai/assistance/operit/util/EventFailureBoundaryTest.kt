package com.ai.assistance.operit.util

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class EventFailureBoundaryTest {
    @Test fun executionAndCleanupFailuresDoNotCancelTheDispatcherOrLaterEvents() = runBlocking {
        val errors = mutableListOf<String>()
        val completed = mutableListOf<String>()
        launch {
            assertFalse(EventFailureBoundary.run({ errors.add(it.message.orEmpty()) }) {
                try { completed.add("started") } finally { error("cleanup failed") }
            })
        }.join()
        assertTrue(isActive)
        launch {
            assertFalse(EventFailureBoundary.run({ errors.add(it.message.orEmpty()) }) {
                coroutineScope { launch { error("child failed") } }
            })
        }.join()
        assertTrue(isActive)
        launch {
            assertTrue(EventFailureBoundary.run({ errors.add(it.message.orEmpty()) }) { completed.add("next") })
        }.join()
        assertEquals(listOf("cleanup failed", "child failed"), errors)
        assertEquals(listOf("started", "next"), completed)
    }
    @Test fun cancellationRemainsCancellationAndDoesNotCreateFailureReport() = runBlocking {
        var reported = false
        val job = launch {
            EventFailureBoundary.run({ reported = true }) { throw CancellationException("user replied") }
            fail("cancelled event cannot continue")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(reported)
        assertTrue(isActive)
    }
}
