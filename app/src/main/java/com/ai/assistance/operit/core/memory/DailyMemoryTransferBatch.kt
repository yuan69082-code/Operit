package com.ai.assistance.operit.core.memory

import android.os.SystemClock
import kotlinx.coroutines.yield

/** Yield between durable steps. A time slice never cancels a possibly committed write. */
internal object DailyMemoryTransferBatch {
    const val MAX_STEPS = 32
    const val MAX_MILLIS = 15_000L

    suspend fun run(
        now: () -> Long = { SystemClock.elapsedRealtime() },
        step: suspend () -> Boolean
    ): Int {
        val started = now()
        var completed = 0
        while (completed < MAX_STEPS && now() - started < MAX_MILLIS) {
            yield()
            if (!step()) break
            completed++
        }
        return completed
    }
}
