package com.ai.assistance.operit.core.companion

import android.app.Application
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.core.MessageProcessingDelegate
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AssistantWindowRouterTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun browsingAnotherAssistantKeepsPreparingDecision() = checkRouting(false, "B")
    @Test fun browsingAnotherAssistantKeepsOwnedStream() = checkRouting(true, "B")
    @Test fun changingSameInboxInterruptsPreparingDecision() = checkRouting(false, "A")
    @Test fun changingSameInboxInterruptsOwnedStream() = checkRouting(true, "A")
    @Test fun firstVisitToAnotherAssistantDoesNotCancelDream() = checkRouting(false, "C", dream = true)
    @Test fun sameAssistantCanRedirectDuringDream() = checkRouting(false, "A", dream = true)

    private fun checkRouting(streaming: Boolean, selected: String, dream: Boolean = false) {
        AssistantWindowRouter.selected(context, "A", "a1")
        if (!dream) AssistantWindowRouter.selected(context, "B", "b1")
        val runtime = CompanionRuntime::class.java
        fun field(name: String) = runtime.getDeclaredField(name).apply { isAccessible = true }
        val generation = field("generation").get(null) as AtomicLong
        val epoch = generation.get()
        val decision = field("decision")
        @Suppress("UNCHECKED_CAST")
        val owners = field("owned").get(null) as AtomicReference<Any?>
        val oldDecision = decision.get(null)
        val oldWindow = field("decisionWindow").get(null)
        val oldOwner = owners.getAndSet(null)
        // Study events start with only a destination. Dreams have a role and no chat stream.
        val wait: suspend CoroutineScope.() -> Unit = { awaitCancellation() }
        val launch = runtime.declaredMethods.single { it.name == "launchEvent" }.apply { isAccessible = true }
        val job = launch.invoke(CompanionRuntime, CoroutineScope(Dispatchers.Unconfined), context,
            epoch, if (dream) "生活活动" else "书房事件", "a1", if (dream) "A" else "",
            if (dream) "dream:example" else "study:example", wait) as Job
        try {
            assertSame(job, decision.get(null))
            if (streaming) {
                val core = mock<ChatServiceCore>()
                val delegate = mock<MessageProcessingDelegate>()
                whenever(core.getMessageProcessingDelegate()).thenReturn(delegate)
                val turn = runtime.declaredClasses.single { it.simpleName == "OwnedTurn" }
                owners.set(turn.declaredConstructors.single { it.parameterCount == 6 }
                    .apply { isAccessible = true }.newInstance(core, "a1", epoch, "A", "wake", "study:example"))
            }
            AssistantWindowRouter.selected(context, "A", "a1")
            assertTrue(job.isActive)
            AssistantWindowRouter.selected(context, selected, "new")
            assertEquals("new", AssistantWindowRouter.chat(context, selected))
            if (selected != "A") {
                assertEquals("a1", AssistantWindowRouter.chat(context, "A"))
                assertTrue("浏览另一助手不应取消 A 的后台活动", job.isActive)
                assertEquals(epoch, generation.get())
                assertEquals(streaming, CompanionRuntime.isWake("a1"))
                CompanionRuntime.noteUserInteraction(messageInterrupt = true)
            }
            assertTrue(job.isCancelled)
            assertFalse(CompanionRuntime.isWake("a1"))
            assertEquals(epoch + 1, generation.get())
        } finally {
            job.cancel()
            owners.set(oldOwner)
            decision.set(null, oldDecision)
            field("decisionWindow").set(null, oldWindow)
        }
    }
}
