package com.ai.assistance.operit.ui.features.chat.viewmodel

import com.ai.assistance.operit.data.model.InputProcessingState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class ChatFailureKind { REPLY, GROUP_MEMBER, SEND, WORKSPACE, SUMMARY, ACTION }

internal data class ChatFailureFeedback(
    val kind: ChatFailureKind,
    val detail: String,
    val eventId: Long = 0,
)

/** UI notices have the chat ID of the action that produced them, even after a window switch. */
internal class ChatFailureFeedbackStore {
    private val nextId = AtomicLong()
    private val notices = MutableStateFlow<Map<String, ChatFailureFeedback>>(emptyMap())
    val state = notices.asStateFlow()

    fun report(chatId: String, kind: ChatFailureKind, detail: String) {
        val notice = ChatFailureFeedback(kind, detail, nextId.incrementAndGet())
        notices.update { current ->
            if ((current[chatId]?.eventId ?: 0L) < notice.eventId) current + (chatId to notice)
            else current
        }
    }

    fun clearReply(chatId: String) {
        notices.update {
            when (it[chatId]?.kind) {
                ChatFailureKind.REPLY, ChatFailureKind.GROUP_MEMBER -> it - chatId
                else -> it
            }
        }
    }
}

internal fun conversationFailureFeedback(
    inputState: InputProcessingState,
    notice: ChatFailureFeedback?,
): List<ChatFailureFeedback> = when (notice?.kind) {
    // A group report can describe a single failed member while the rest of the round continues.
    ChatFailureKind.REPLY, ChatFailureKind.GROUP_MEMBER -> listOf(notice)
    else -> listOfNotNull(
        (inputState as? InputProcessingState.Error)?.let { ChatFailureFeedback(ChatFailureKind.REPLY, it.message) },
        notice,
    )
}
