package com.ai.assistance.operit.api.chat.llmprovider

import kotlinx.coroutines.delay

internal object LlmRetryPolicy {
    const val MAX_RETRY_ATTEMPTS = 5
    private const val RETRY_BASE_DELAY_MS = 1_000L
    private const val RETRY_MAX_DELAY_MS = 16_000L

    // Network retries consume the overall budget, but do not mean a credential
    // has been rejected. Keep the two counts separate for each send.
    class RequestErrors(private val keys: ApiKeyProvider) {
        private var accountRejections = 0

        suspend fun terminal(error: Exception): Boolean {
            // Preserve deterministic rejections even when a streaming adapter wrapped the HTTP error.
            val causes = generateSequence<Throwable>(error) { it.cause }.take(8)
            val code = causes.filterIsInstance<HttpStatusCodeException>().firstOrNull()?.statusCode
                ?: return causes.any { cause ->
                    val detail = cause.message.orEmpty()
                    detail.contains("context_length_exceeded", ignoreCase = true) ||
                        (detail.contains("maximum context length", ignoreCase = true) &&
                            detail.contains("tokens", ignoreCase = true))
                }
            return when (code) {
                408, 409, 425, 429 -> false
                401, 402, 403 -> ++accountRejections >= keys.getCandidateKeyCount()
                else -> code in 400..499
            }
        }
    }

    fun nextDelayMs(retryAttempt: Int, error: Exception? = null): Long {
        val normalizedAttempt = retryAttempt.coerceAtLeast(1)
        val exponent = (normalizedAttempt - 1).coerceAtMost(4)
        val backoff = (RETRY_BASE_DELAY_MS * (1L shl exponent)).coerceAtMost(RETRY_MAX_DELAY_MS)
        val retryAfter = generateSequence<Throwable>(error) { it.cause }.take(8)
            .filterIsInstance<HttpStatusCodeException>()
            .firstOrNull { it.statusCode == 429 }?.retryAfterMs
        return maxOf(backoff, retryAfter ?: 0L)
    }

    // cancelStreaming() can run after the HTTP call has closed. Give the existing
    // cancellation check a chance to exit even during a long Retry-After window.
    suspend fun awaitRetry(delayMs: Long, cancelled: () -> Boolean) {
        var remaining = delayMs
        while (remaining > 0 && !cancelled()) {
            val step = minOf(remaining, 1_000L)
            delay(step)
            remaining -= step
        }
    }
}
