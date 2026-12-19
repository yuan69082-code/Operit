package com.ai.assistance.operit.ui.features.chat.viewmodel

import org.junit.Assert.*
import org.junit.Test

class PendingHandoffTest {
    @Test fun aRejectedInputDoesNotReplayOnAnUnrelatedBusyToIdleTransition() {
        val queue = PendingMessageQueueStore()
        queue.enqueue("a", "do once", true)
        val message = queue.states.value.getValue("a").messages.single()
        assertTrue(queue.finish(requireNotNull(queue.begin("a", message.id)), false))
        queue.consumeAutoDequeueSignal("a", true)
        assertFalse(queue.consumeAutoDequeueSignal("a", false))
        val retry = requireNotNull(queue.begin("a", message.id))
        assertEquals(message.id, retry.message.id)
        assertTrue(queue.finish(retry, true))
    }

    @Test fun summaryCanAcknowledgeSeveralInputsWithoutAnotherModelTurn() {
        val queue = PendingMessageQueueStore()
        repeat(2) { queue.enqueue("chat", "same text", isQueueBlocked = true) }
        val items = queue.states.value.getValue("chat").messages
        for (item in items) {
            assertTrue(queue.consumeAutoDequeueSignal("chat", isQueueBlocked = false))
            val sending = requireNotNull(queue.begin("chat", item.id))
            assertNull(queue.remove("chat", item.id))
            assertTrue(queue.finish(sending, accepted = true))
        }
        assertFalse(queue.consumeAutoDequeueSignal("chat", isQueueBlocked = false))
        assertTrue(queue.states.value.getValue("chat").messages.isEmpty())
    }

    @Test fun failedTransferKeepsOriginalOrderAndLateCallbacksCannotAffectANewWindow() {
        val queue = PendingMessageQueueStore()
        queue.enqueue("chat", "first", true)
        queue.enqueue("chat", "second", true)
        val items = queue.states.value.getValue("chat").messages
        val sending = requireNotNull(queue.begin("chat", items.last().id))
        assertTrue(queue.finish(sending, accepted = false))
        assertEquals(items, queue.states.value.getValue("chat").messages)
        assertFalse(queue.consumeAutoDequeueSignal("chat", false))
        val retry = requireNotNull(queue.begin("chat", items.last().id))
        queue.removeChat("chat")
        queue.enqueue("chat", "new", false)
        assertFalse(queue.finish(retry, accepted = true))
        assertEquals("new", queue.states.value.getValue("chat").messages.single().text)
    }
}
