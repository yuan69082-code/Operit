package com.ai.assistance.operit.ui.features.chat.voice

import com.ai.assistance.operit.data.model.InputProcessingState
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout

/** A late tool result starts a new provider request, not a retry of the caller's input.
 * Give that continuation one fresh interval. More tools cannot extend the call indefinitely. */
internal suspend fun awaitVoiceCallReply(
    response: Deferred<String>,
    failure: Deferred<InputProcessingState.Error>,
    toolContinuation: Deferred<Unit>
): String {
    suspend fun waitInterval(allowRenewal: Boolean): String? = withTimeout(180_000L) {
        select<String?> {
            response.onAwait { it }
            failure.onAwait { error(it.message) }
            if (allowRenewal) toolContinuation.onAwait { null }
        }
    }
    return waitInterval(true) ?: checkNotNull(waitInterval(false))
}
