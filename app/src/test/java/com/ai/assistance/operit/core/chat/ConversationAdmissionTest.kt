package com.ai.assistance.operit.core.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ConversationAdmissionTest {
    @Test fun twoComposersWaitForCleanupAndThenObserveThePrecedingSend() = runTest {
        val admission = ConversationAdmission()
        val oldCleanup = CompletableDeferred<Unit>()
        val firstSend = CompletableDeferred<Unit>()
        val starts = mutableListOf<String>()
        launch { admission.enter("same", { oldCleanup.await() }) { starts += "main" } }
        launch { admission.enter("same", { firstSend.await() }) { starts += "floating" } }
        runCurrent()
        assertTrue(starts.isEmpty())
        oldCleanup.complete(Unit)
        runCurrent()
        assertEquals(listOf("main"), starts)
        firstSend.complete(Unit)
        runCurrent()
        assertEquals(listOf("main", "floating"), starts)
    }
    @Test fun cancellingAWaitingSendDoesNotLeaveTheConversationLocked() = runTest {
        val admission = ConversationAdmission()
        val blocked = CompletableDeferred<Unit>()
        var started = false
        val waiting = launch { admission.enter("chat", { blocked.await() }) { fail("cancelled input started") } }
        runCurrent()
        waiting.cancel(); waiting.join()
        admission.enter("chat", {}) { started = true }
        assertTrue(started)
    }
}
