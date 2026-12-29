package com.ai.assistance.operit.core.tools

import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CliProxyCancellationTest {
    @Test(timeout = 10_000)
    fun waitingProxyBelongsToItsCollectorAndNormalSyncAndStreamCallsStillReturnOneResult() = runBlocking {
        val tool = AITool("synthetic_proxy")
        val result = ToolResult(tool.name, true, StringResultData("fixture"))
        val entered = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var calls = 0
        val executor = cliProxyExecutor {
            entered.complete(Unit)
            answer.await()
            calls++
            result
        }
        val pending = executor.invokeAndStream(tool)
        assertFalse(entered.isCompleted)
        val owner = launch(start = CoroutineStart.UNDISPATCHED) { pending.single() }
        assertTrue(entered.isCompleted)
        owner.cancelAndJoin()
        answer.complete(Unit)
        assertEquals(0, calls)

        assertEquals(result, executor.invokeAndStream(tool).single())
        assertEquals(result, executor.invoke(tool))
        assertEquals(2, calls)
    }
}
