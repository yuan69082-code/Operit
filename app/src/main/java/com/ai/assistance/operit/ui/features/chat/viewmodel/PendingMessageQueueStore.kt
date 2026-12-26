package com.ai.assistance.operit.ui.features.chat.viewmodel

import com.ai.assistance.operit.ui.features.chat.components.style.input.common.PendingQueueMessageItem
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PendingMessageQueueState(
    val messages: List<PendingQueueMessageItem> = emptyList(),
    val isExpanded: Boolean = true,
    val wasBlocked: Boolean = false,
    val suppressNextAutoDequeue: Boolean = false,
    val sendFailures: Map<Long, String> = emptyMap(),
)

internal class PendingMessageQueueStore {
    private val lock = Any()
    // Object identity separates attempts. A late rejection from a previous attempt
    // cannot unlock or delete a retry, even though its durable message ID is the same.
    internal class Handoff(val chatId: String, val message: PendingQueueMessageItem)
    private val handingOff = mutableMapOf<String, Handoff>()
    private val rejected = mutableSetOf<Pair<String, Long>>()
    private val _states = MutableStateFlow<Map<String, PendingMessageQueueState>>(emptyMap())

    val states: StateFlow<Map<String, PendingMessageQueueState>> = _states.asStateFlow()

    fun enqueue(chatId: String, text: String, isQueueBlocked: Boolean) {
        synchronized(lock) {
            updateState(chatId) { state ->
                state.copy(
                    messages = state.messages + PendingQueueMessageItem(UUID.randomUUID().mostSignificantBits, text),
                    isExpanded = true,
                    // Keep an unconsumed idle transition while the UI debounce restarts.
                    wasBlocked = state.wasBlocked || isQueueBlocked,
                )
            }
        }
    }

    fun remove(chatId: String, messageId: Long): PendingQueueMessageItem? = synchronized(lock) {
        if (handingOff[chatId]?.message?.id == messageId) return@synchronized null
        val state = _states.value[chatId] ?: return@synchronized null
        val messageIndex = state.messages.indexOfFirst { item -> item.id == messageId }
        if (messageIndex < 0) return@synchronized null

        val message = state.messages[messageIndex]
        rejected.remove(chatId to messageId)
        updateState(chatId) {
            it.copy(
                messages = it.messages.filterNot { item -> item.id == messageId },
                sendFailures = it.sendFailures - messageId,
            )
        }
        message
    }

    fun begin(chatId: String, messageId: Long): Handoff? = synchronized(lock) {
        if (chatId in handingOff) return@synchronized null
        val item = _states.value[chatId]?.messages?.singleOrNull { it.id == messageId }
            ?: return@synchronized null
        Handoff(chatId, item).also { handingOff[chatId] = it }
    }

    fun finish(attempt: Handoff, accepted: Boolean, failureDetail: String? = null): Boolean = synchronized(lock) {
        val chat = attempt.chatId
        if (handingOff[chat] !== attempt) return@synchronized false
        handingOff.remove(chat)
        val receipt = chat to attempt.message.id
        if (accepted) rejected.remove(receipt) else rejected.add(receipt)
        updateState(chat) { state ->
            val remaining = if (accepted) state.messages.filterNot { it.id == attempt.message.id } else state.messages
            // A durable inbox may acknowledge while the model is still busy or asleep,
            // without another idle transition. Rejections await explicit action.
            val messageId = attempt.message.id
            val sendFailures = when {
                accepted -> state.sendFailures - messageId
                failureDetail != null -> (state.sendFailures - messageId) + (messageId to failureDetail)
                else -> state.sendFailures
            }
            state.copy(
                messages = remaining,
                wasBlocked = accepted && remaining.isNotEmpty(),
                sendFailures = sendFailures,
            )
        }
        true
    }

    fun restore(chatId: String, message: PendingQueueMessageItem) {
        synchronized(lock) {
            updateState(chatId) { state ->
                if (state.messages.any { item -> item.id == message.id }) {
                    state
                } else {
                    state.copy(messages = listOf(message) + state.messages)
                }
            }
        }
    }

    fun setExpanded(chatId: String, expanded: Boolean) {
        synchronized(lock) {
            updateState(chatId) { state -> state.copy(isExpanded = expanded) }
        }
    }

    fun suppressNextAutoDequeue(chatId: String) {
        synchronized(lock) {
            updateState(chatId) { state -> state.copy(suppressNextAutoDequeue = true) }
        }
    }

    fun consumeAutoDequeueSignal(chatId: String, isQueueBlocked: Boolean): Boolean =
        synchronized(lock) {
            val state = _states.value[chatId] ?: return@synchronized false
            val shouldAutoDequeue =
                chatId !in handingOff && state.wasBlocked &&
                    !isQueueBlocked &&
                    !state.suppressNextAutoDequeue &&
                    state.messages.isNotEmpty() &&
                    (chatId to state.messages.first().id) !in rejected
            updateState(chatId) {
                it.copy(
                    wasBlocked = isQueueBlocked,
                    suppressNextAutoDequeue =
                        if (isQueueBlocked) it.suppressNextAutoDequeue else false,
                )
            }
            shouldAutoDequeue
        }

    fun removeChat(chatId: String) {
        synchronized(lock) {
            handingOff.remove(chatId)
            rejected.removeAll { it.first == chatId }
            if (chatId in _states.value) {
                _states.value = _states.value - chatId
            }
        }
    }

    private fun updateState(
        chatId: String,
        transform: (PendingMessageQueueState) -> PendingMessageQueueState,
    ) {
        val updatedStates = _states.value.toMutableMap()
        updatedStates[chatId] = transform(updatedStates[chatId] ?: PendingMessageQueueState())
        _states.value = updatedStates
    }
}
