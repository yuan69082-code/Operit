package com.ai.assistance.operit.ui.features.chat.voice

import com.ai.assistance.operit.data.model.InputProcessingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceCallReplyWaitTest {
    private val response = CompletableDeferred<String>()
    private val failure = CompletableDeferred<InputProcessingState.Error>()
    private val continuation = CompletableDeferred<Unit>()

    @Test fun slowFirstRoundLeavesTimeForTheActualToolFollowUp() = runTest {
        val answer = async { awaitVoiceCallReply(response, failure, continuation) }
        advanceTimeBy(164_000)
        continuation.complete(Unit)
        advanceTimeBy(30_000)
        assertTrue(answer.isActive)
        response.complete("收到")
        assertEquals("收到", answer.await())
    }

    @Test fun aDifferentCallCannotExtendThisTurnsDeadline() = runTest {
        val otherResponse = CompletableDeferred<String>()
        val otherContinuation = CompletableDeferred<Unit>()
        val other = async { awaitVoiceCallReply(otherResponse, CompletableDeferred(), otherContinuation) }
        val answer = async { runCatching { awaitVoiceCallReply(response, failure, continuation) } }
        advanceTimeBy(150_000)
        otherContinuation.complete(Unit)
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(answer.isCompleted)
        assertTrue(answer.await().exceptionOrNull() is TimeoutCancellationException)
        assertTrue(other.isActive)
        otherResponse.complete("")
        assertEquals("", other.await())
    }

    @Test fun moreToolsCannotRenewTheSameIntervalAgain() = runTest {
        val answer = async { runCatching { awaitVoiceCallReply(response, failure, continuation) } }
        advanceTimeBy(164_000)
        assertTrue(continuation.complete(Unit))
        advanceTimeBy(100_000)
        assertFalse(continuation.complete(Unit))
        advanceTimeBy(80_000)
        runCurrent()
        assertTrue(answer.isCompleted)
        assertTrue(answer.await().exceptionOrNull() is TimeoutCancellationException)
    }

    @Test fun failureAndHangupStillStopTheWait() = runTest {
        val first = async { awaitVoiceCallReply(response, failure, continuation) }
        continuation.complete(Unit)
        runCurrent()
        first.cancelAndJoin()
        assertTrue(first.isCancelled)
        val next = async { runCatching { awaitVoiceCallReply(response, failure, CompletableDeferred(Unit)) } }
        runCurrent()
        failure.complete(InputProcessingState.Error("中断"))
        runCurrent()
        assertTrue(next.isCompleted)
        assertEquals("中断", next.await().exceptionOrNull()?.message)
    }
}
