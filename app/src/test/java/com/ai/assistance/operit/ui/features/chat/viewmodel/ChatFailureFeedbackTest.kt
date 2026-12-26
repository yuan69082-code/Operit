package com.ai.assistance.operit.ui.features.chat.viewmodel

import com.ai.assistance.operit.api.chat.enhance.ExecutionInputState
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.PendingQueueMessageItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFailureFeedbackTest {
    @Test fun delayedGroupFailureStaysWithAAndClosingANoticeDoesNotRevokeB() {
        val ui = UiStateDelegate()
        val a = ExecutionInputState().apply { begin(1) }
        val b = ExecutionInputState().apply { begin(2) }
        val selected = mapOf("A" to a, "B" to b)
        fun feedback(chatId: String) =
            conversationFailureFeedback(selected.getValue(chatId).state.value, ui.chatFailureFeedback.value[chatId])

        val receiving = InputProcessingState.Receiving("The selected chat is receiving")
        assertTrue(b.publish(2, receiving))
        assertTrue(a.publish(1, InputProcessingState.Error("A timed out")))
        ui.showChatFailure("A", ChatFailureKind.REPLY, "A timed out")

        assertNull(ui.errorMessage.value)
        assertTrue(feedback("B").isEmpty())
        // Closing another visible application notice must have the same display-only behavior.
        ui.showErrorMessage("Application notice")
        ui.clearError()
        assertNull(ui.errorMessage.value)
        assertEquals(receiving, b.state.value)
        assertTrue(b.publish(2, InputProcessingState.Receiving("Next chunk in B")))
        assertEquals("A timed out", feedback("A").single().detail)
        assertEquals(ChatFailureKind.REPLY, feedback("A").single().kind)
    }

    @Test fun memberFailureRemainsReadableWhenAnotherMemberContinues() {
        val ui = UiStateDelegate()
        ui.showChatFailure("A", ChatFailureKind.GROUP_MEMBER, "One member timed out")
        val continuing = conversationFailureFeedback(InputProcessingState.Receiving("Another member"), ui.chatFailureFeedback.value["A"])
        assertEquals(ChatFailureKind.GROUP_MEMBER, continuing.single().kind)
        val earlierId = continuing.single().eventId
        ui.showChatFailure("A", ChatFailureKind.GROUP_MEMBER, "One member timed out")
        assertTrue(ui.chatFailureFeedback.value.getValue("A").eventId > earlierId)
        ui.clearChatReplyFailure("A")
        assertTrue(conversationFailureFeedback(InputProcessingState.Completed, ui.chatFailureFeedback.value["A"]).isEmpty())
    }

    @Test fun sameItemReceiptClearsOnlyItsSendFailure() {
        val queue = PendingMessageQueueStore()
        val ui = UiStateDelegate()
        val running = ExecutionInputState().apply { begin(2) }
        val receiving = InputProcessingState.Receiving("B is receiving")
        assertTrue(running.publish(2, receiving))

        val first = PendingQueueMessageItem(1, "First queued message")
        val second = PendingQueueMessageItem(2, "Second queued message")
        queue.restore("A", second)
        queue.restore("A", first)
        queue.restore("B", second) // Reusing an ID still requires the same conversation.
        val earlier = checkNotNull(queue.begin("A", first.id))
        assertTrue(queue.finish(earlier, accepted = false, failureDetail = "First send rejected"))
        assertTrue(queue.finish(checkNotNull(queue.begin("B", second.id)), accepted = false, failureDetail = "B send rejected"))
        val original = checkNotNull(queue.begin("A", second.id))
        assertTrue(queue.finish(original, accepted = false, failureDetail = "Second send rejected"))
        ui.showChatFailure("A", ChatFailureKind.WORKSPACE, "Workspace failed independently")

        fun failures(chat: String, state: InputProcessingState) =
            conversationFailureFeedback(state, ui.chatFailureFeedback.value[chat], queue.states.value[chat])

        val retry = checkNotNull(queue.begin("A", second.id))
        assertEquals(listOf("Workspace failed independently", "Second send rejected"),
            failures("A", InputProcessingState.Completed).map { it.detail })
        assertFalse(queue.finish(original, accepted = true))
        assertEquals("Second send rejected", failures("A", InputProcessingState.Completed).last().detail)

        assertTrue(queue.finish(retry, accepted = true))
        assertFalse(queue.finish(original, accepted = false, failureDetail = "Late failure"))
        assertEquals(listOf(first), queue.states.value.getValue("A").messages)
        assertEquals(listOf("Workspace failed independently", "First send rejected"),
            failures("A", InputProcessingState.Completed).map { it.detail })
        assertEquals(receiving, running.state.value)
        assertEquals("B send rejected", failures("B", running.state.value).single().detail)
        assertTrue(running.publish(2, InputProcessingState.Receiving("B keeps receiving")))
    }

    @Test fun receiptForTheOnlyFailedQueuedMessageLeavesNoSendNotice() {
        val queue = PendingMessageQueueStore()
        val item = PendingQueueMessageItem(1, "Only message")
        queue.restore("A", item)
        assertTrue(queue.finish(checkNotNull(queue.begin("A", item.id)), accepted = false, failureDetail = "Send failed"))
        val retry = checkNotNull(queue.begin("A", item.id))
        val receiving = InputProcessingState.Receiving("Reply")
        fun failures() = conversationFailureFeedback(receiving, null, queue.states.value["A"])
        assertEquals(ChatFailureKind.SEND, failures().single().kind)
        assertTrue(queue.finish(retry, accepted = true))
        assertTrue(failures().isEmpty())
    }

    @Test fun replyErrorAndPreSendRejectionAreDistinctFromSuccessAndCancellation() {
        assertEquals(ChatFailureKind.REPLY,
            conversationFailureFeedback(InputProcessingState.Error("HTTP 402"), null).single().kind)
        for (state in listOf(InputProcessingState.Idle, InputProcessingState.Completed, InputProcessingState.Receiving("reply"))) {
            assertTrue(conversationFailureFeedback(state, null).isEmpty())
        }
        val ui = UiStateDelegate()
        ui.showChatFailure("A", ChatFailureKind.SEND, "The original draft is still available")
        assertEquals(ChatFailureKind.SEND,
            conversationFailureFeedback(InputProcessingState.Idle, ui.chatFailureFeedback.value["A"]).single().kind)
        assertFalse(ui.chatFailureFeedback.value.containsKey("B"))
    }
}
