package com.ai.assistance.operit.api.chat.llmprovider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmRequestLifecycleTest {
    private fun keys(size: Int) = object : ApiKeyProvider {
        override suspend fun getApiKey(): String = error("Checking rejection must not rotate the key")
        override suspend fun getCandidateKeyCount(): Int = size
    }

    @Test fun rejectsInvalidRequestsButPreservesTransientRetriesAndKeyRotation() = runBlocking {
        val errors = LlmRetryPolicy.RequestErrors(keys(3))
        assertTrue(errors.terminal(java.io.IOException("request failed", OpenAIProvider.HttpStatusException("bad", 400))))
        assertTrue(errors.terminal(java.io.IOException("maximum context length is 1048576 tokens, requested 2178772")))
        assertFalse(errors.terminal(java.io.IOException("connection reset")))
        for (code in listOf(401, 402, 403)) {
            val error = OpenAIProvider.HttpStatusException("rejected", code)
            assertTrue(LlmRetryPolicy.RequestErrors(keys(1)).terminal(error))
            val pool = LlmRetryPolicy.RequestErrors(keys(2))
            assertFalse(pool.terminal(java.io.IOException("network unavailable")))
            assertFalse(pool.terminal(error))
            assertTrue(pool.terminal(error))
        }
        for (code in listOf(400, 404, 422)) {
            assertTrue(LlmRetryPolicy.RequestErrors(keys(3)).terminal(ClaudeProvider.HttpStatusException("invalid", code)))
        }
        for (code in listOf(408, 409, 425, 429, 503)) {
            assertFalse(LlmRetryPolicy.RequestErrors(keys(1)).terminal(OpenAIProvider.HttpStatusException("later", code)))
        }
    }

    @Test fun cancellationFollowsTheExactCall() = runBlocking {
        val client = OkHttpClient()
        val request = Request.Builder().url("http://localhost/").build()
        val first = client.newCall(request)
        val other = client.newCall(request)
        val entered = CompletableDeferred<Unit>()
        withTimeout(5_000L) {
            val task = launch {
                first.withCancellableIo {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            entered.await()
            task.cancelAndJoin()
        }
        assertTrue(first.isCanceled())
        other.withCancellableIo { }
        assertFalse(other.isCanceled())
    }
}
