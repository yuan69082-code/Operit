package com.ai.assistance.operit.util

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.coroutineScope

/** Catch inside the launched child: a catch around join cannot undo parent cancellation. */
object EventFailureBoundary {
    suspend fun run(onFailure: (Exception) -> Unit, block: suspend () -> Unit): Boolean {
        return try {
            coroutineScope { block() }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onFailure(failure)
            false
        }
    }

    fun handler(context: Context, source: String) = CoroutineExceptionHandler { _, failure ->
        // JVM/native fatal errors cannot be made safe by swallowing them.
        if (failure !is Exception) throw failure
        BugNotebook.capture(context, source, "独立任务未完成", failure)
    }
}
