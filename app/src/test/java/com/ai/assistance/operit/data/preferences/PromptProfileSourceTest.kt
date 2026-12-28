package com.ai.assistance.operit.data.preferences

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptProfileSourceTest {
    private val request = PromptProfileSource("B", "memory_Q", 4L)

    @Test fun independentProfileKeepsItsOwnText() = runBlocking {
        assertEquals("B-only", request.read({ true }, { 4L }) { id ->
            assertEquals("memory_Q", id)
            "  B-only\n"
        })
    }

    @Test fun blockedOrPreviouslyReassignedProfileIsNeverOpened() = runBlocking {
        assertEquals("", request.read({ false }, { 4L }) { error("blocked read") })
        assertEquals("", request.read({ true }, { 6L }) { error("old generation") })
    }

    @Test fun switchAwayAndBackWhileReadingInvalidatesTheResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var generation = 4L
        var profile = "memory_Q"
        val response = async {
            request.read({ profile == request.profile }, { generation }) {
                started.complete(Unit)
                release.await()
                "before reassignment"
            }
        }
        started.await()
        for (next in listOf("memory_R", "memory_Q")) {
            profile = next
            generation++
        }
        release.complete(Unit)
        assertEquals("", response.await())
    }

    @Test fun disablingProfileOrLosingAccessDiscardsTheRead() = runBlocking {
        var permitted = true
        assertEquals("", request.read({ permitted }, { 4L }) {
            permitted = false
            "stale profile"
        })
    }

    @Test fun cancellationIsNotConvertedIntoAnEmptyProfile() = runBlocking {
        val result = runCatching { request.read({ true }, { 4L }) { throw CancellationException() } }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }
}
