package com.ai.assistance.operit.api.chat.llmprovider

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RetryAfterPolicyTest {
    @Test fun explicitRateLimitIsAMinimumAcrossProviders() {
        val openAi = OpenAIProvider.HttpStatusException("limit", 429, retryAfterMs = 45_000)
        val claude = ClaudeProvider.HttpStatusException("limit", 429, retryAfterMs = 100)
        assertEquals(45_000L, LlmRetryPolicy.nextDelayMs(1, IOException("wrapped", openAi)))
        assertEquals(2_000L, LlmRetryPolicy.nextDelayMs(2, claude))
        assertEquals(1_000L, LlmRetryPolicy.nextDelayMs(1, IOException("reset")))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun manualCancellationInterruptsLongWaitBeforeAnotherSend() = runTest {
        LlmRetryPolicy.awaitRetry(60_000) { currentTime >= 1_000L }
        assertEquals(1_000L, currentTime)
        LlmRetryPolicy.awaitRetry(1_250) { false }
        assertEquals(2_250L, currentTime)
    }
}
