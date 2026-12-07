package com.ai.assistance.operit.core.companion

import android.app.Application
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CompanionRuntimeInterruptionTest {
    @Test fun interruptedWakeReleasesItsActivityAndFinishesItsScheduleBeforeNextInput() = runTest {
        // A distinct dispatcher is essential: the bug is cancellation on the return from
        // Main, which an unconfined or same-dispatcher test does not exercise.
        Dispatchers.setMain(StandardTestDispatcher(testScheduler, "main"))
        val ref = ActivityNotes.Ref("role", "interrupted-${UUID.randomUUID()}", "wake")
        val next = ref.copy(id = "user-message")
        val schedule = JSONObject().put("at", 100L).put("purpose", "read")
        CompanionSchedule.claim(schedule, "ticket", 100L)
        ActivityNotes.acquire(ref) { }
        try {
            var finalized = false
            val wake = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    // noteUserInteraction has already detached OwnedTurn in this path.
                    CompanionRuntime.releaseTurn(-1L)
                    ActivityNotes.release(ref)
                    CompanionSchedule.finish(schedule, "ticket", false, 200L, true)
                    finalized = true
                }
            }
            wake.cancel()
            val barrier = requireNotNull(completionBarrier(wake))
            val foreground = launch {
                barrier.join()
                assertTrue(finalized)
                ActivityNotes.acquire(next) { }
            }
            runCurrent()

            assertTrue(wake.isCompleted)
            assertTrue(wake.isCancelled)
            assertTrue(foreground.isCompleted)
            assertFalse(foreground.isCancelled)
            // Its owner coroutine has also finished; no completed owner retains a lease.
            assertNull(ActivityNotes.current(ref.chat))
            assertTrue(next.released.isCompleted)
            assertFalse(schedule.has("running_ticket"))
            assertEquals("interrupted", CompanionSchedule.state(schedule))
        } finally {
            ActivityNotes.release(ref)
            ActivityNotes.release(next)
            Dispatchers.resetMain()
        }
    }

    @Test fun cancellationWhileReleaseIsDispatchedToMainDoesNotSkipTheRemainingCleanup() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler, "main"))
        val ref = ActivityNotes.Ref("role", "releasing-${UUID.randomUUID()}", "wake")
        ActivityNotes.acquire(ref) { }
        try {
            val cleanup = CompletableDeferred<Unit>()
            val wake = launch(start = CoroutineStart.UNDISPATCHED) {
                // Suspends before the queued Main dispatcher runs. Keep the production
                // ordering: the lease release must still run when this call returns.
                CompanionRuntime.releaseTurn(-1L)
                ActivityNotes.release(ref)
                cleanup.complete(Unit)
            }
            assertFalse(wake.isCompleted)
            wake.cancel()
            runCurrent()

            assertTrue(wake.isCompleted)
            assertTrue(wake.isCancelled)
            assertTrue(cleanup.isCompleted)
            assertNull(ActivityNotes.current(ref.chat))
        } finally {
            ActivityNotes.release(ref)
            Dispatchers.resetMain()
        }
    }

    @Test fun normalReleaseLeavesAnotherActivityAlone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler, "main"))
        val ref = ActivityNotes.Ref("role", "other-${UUID.randomUUID()}", "foreground")
        ActivityNotes.acquire(ref) { }
        try {
            CompanionRuntime.releaseTurn(-1L)
            assertSame(ref, ActivityNotes.current(ref.chat))
        } finally {
            ActivityNotes.release(ref)
            Dispatchers.resetMain()
        }
    }
}
