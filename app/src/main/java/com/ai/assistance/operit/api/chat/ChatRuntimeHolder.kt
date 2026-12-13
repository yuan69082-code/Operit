package com.ai.assistance.operit.api.chat

import android.content.Context
import android.content.Intent
import com.ai.assistance.operit.core.chat.hooks.ChatRuntimeHookContext
import com.ai.assistance.operit.core.chat.hooks.ChatRuntimeHookEvent
import com.ai.assistance.operit.core.chat.hooks.ChatRuntimeHookRegistry
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.core.ChatSelectionMode
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ChatRuntimeHolder private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        com.ai.assistance.operit.util.EventFailureBoundary.handler(appContext, "ChatRuntime"))
    private val cores = ConcurrentHashMap<ChatRuntimeSlot, ChatServiceCore>()
    private val conversationAdmission = com.ai.assistance.operit.core.chat.ConversationAdmission()

    internal fun isSummarizingChat(chatId: String) =
        cores.values.any { it.getMessageCoordinationDelegate().summarizingChatId.value == chatId }

    internal suspend fun awaitChatSummary(chatId: String) {
        // A wake can already hold its ActivityNotes lease here. Waiting on that lease
        // through withReadyConversation would make it wait for its own completion.
        cores.values.forEach { core ->
            core.getMessageCoordinationDelegate().summarizingChatId.first { it != chatId }
            core.getMessageProcessingDelegate().awaitSummaryForChat(chatId)
        }
    }

    suspend fun <T> withReadyConversation(chatId: String, start: () -> T): T =
        conversationAdmission.enter(chatId, awaitReady = {
            cores.values.forEach { core ->
                core.getMessageCoordinationDelegate().awaitSummaryCancellation()
                core.getMessageProcessingDelegate().awaitIdleForChat(chatId)
            }
            com.ai.assistance.operit.core.companion.ActivityNotes.awaitAvailable(chatId)
        }, start = start)
    private val _activeConversationCount = MutableStateFlow(0)
    val activeConversationCount: StateFlow<Int> = _activeConversationCount.asStateFlow()
    private val _activeStreamingChatIds = MutableStateFlow<Set<String>>(emptySet())
    val activeStreamingChatIds: StateFlow<Set<String>> = _activeStreamingChatIds.asStateFlow()
    private val _inputProcessingStateByChatId = MutableStateFlow<Map<String, InputProcessingState>>(emptyMap())
    val inputProcessingStateByChatId: StateFlow<Map<String, InputProcessingState>> = _inputProcessingStateByChatId.asStateFlow()
    private val liveMessages = ConcurrentHashMap<Pair<String, Long>, ChatMessage>()
    private val _currentSessionToolCount = MutableStateFlow(0)
    val currentSessionToolCount: StateFlow<Int> = _currentSessionToolCount.asStateFlow()

    init {
        ChatRuntimeSlot.values().forEach { slot ->
            getCore(slot)
        }
        setupCrossSessionSync()
        observeStats()
        observeRuntimeHooks()
    }

    fun getCore(slot: ChatRuntimeSlot): ChatServiceCore {
        return cores.getOrPut(slot) {
            ChatServiceCore(
                context = appContext,
                coroutineScope = runtimeScope,
                selectionMode = when (slot) {
                    ChatRuntimeSlot.MAIN -> ChatSelectionMode.FOLLOW_GLOBAL
                    ChatRuntimeSlot.FLOATING -> ChatSelectionMode.LOCAL_ONLY
                }
            )
        }
    }

    private fun observeStats() {
        val mainCore = getCore(ChatRuntimeSlot.MAIN)
        val floatingCore = getCore(ChatRuntimeSlot.FLOATING)

        runtimeScope.launch {
            combine(
                mainCore.activeStreamingChatIds,
                floatingCore.activeStreamingChatIds
            ) { mainActiveChatIds, floatingActiveChatIds ->
                mainActiveChatIds + floatingActiveChatIds
            }.collect { ids ->
                _activeStreamingChatIds.value = ids
                _activeConversationCount.value = ids.size
                liveMessages.keys.removeAll { it.first !in ids }
            }
        }

        runtimeScope.launch {
            combine(mainCore.inputProcessingStateByChatId, floatingCore.inputProcessingStateByChatId,
                mainCore.activeStreamingChatIds, floatingCore.activeStreamingChatIds) { main, floating, mainActive, floatingActive ->
                (main.keys + floating.keys).associateWith { id ->
                    if (id in floatingActive && id !in mainActive) floating[id] ?: InputProcessingState.Idle
                    else main[id] ?: floating[id] ?: InputProcessingState.Idle
                }
            }.collect { _inputProcessingStateByChatId.value = it }
        }

        runtimeScope.launch {
            combine(
                mainCore.activeStreamingChatIds,
                mainCore.currentTurnToolInvocationCountByChatId,
                floatingCore.activeStreamingChatIds,
                floatingCore.currentTurnToolInvocationCountByChatId
            ) { mainActiveChatIds, mainCounts, floatingActiveChatIds, floatingCounts ->
                countCurrentTurnToolsForActiveChats(mainActiveChatIds, mainCounts) +
                    countCurrentTurnToolsForActiveChats(floatingActiveChatIds, floatingCounts)
            }.collect { count ->
                _currentSessionToolCount.value = count
            }
        }
    }

    private data class RuntimeHookObservation(
        val stateByChatId: Map<String, InputProcessingState>,
        val activeChatIds: Set<String>,
        val toolInvocationCountByChatId: Map<String, Int>
    )

    private fun observeRuntimeHooks() {
        ChatRuntimeSlot.values().forEach { slot ->
            val core = getCore(slot)
            val previousStates = mutableMapOf<String, InputProcessingState>()
            runtimeScope.launch {
                combine(
                    core.inputProcessingStateByChatId,
                    core.activeStreamingChatIds,
                    core.currentTurnToolInvocationCountByChatId
                ) { stateByChatId, activeChatIds, toolInvocationCountByChatId ->
                    RuntimeHookObservation(
                        stateByChatId = stateByChatId,
                        activeChatIds = activeChatIds,
                        toolInvocationCountByChatId = toolInvocationCountByChatId
                    )
                }.collect { observation ->
                    observation.stateByChatId.forEach { (chatId, state) ->
                        if (chatId == DEFAULT_CHAT_KEY) {
                            return@forEach
                        }
                        if (previousStates[chatId] == state) {
                            return@forEach
                        }
                        previousStates[chatId] = state
                        ChatRuntimeHookRegistry.dispatchAsync(
                            event = ChatRuntimeHookEvent.STATE_CHANGED,
                            context =
                                ChatRuntimeHookContext(
                                    context = appContext,
                                    chatId = chatId,
                                    slot = slot,
                                    state = state,
                                    activeChatIds = observation.activeChatIds,
                                    currentTurnToolInvocationCount =
                                        observation.toolInvocationCountByChatId[chatId] ?: 0,
                                    activeConversationCount = activeConversationCount.value,
                                    currentSessionToolCount = currentSessionToolCount.value
                                )
                        )
                    }

                    val activeStateChatIds = observation.stateByChatId.keys.toSet()
                    val iterator = previousStates.keys.iterator()
                    while (iterator.hasNext()) {
                        val chatId = iterator.next()
                        if (chatId !in activeStateChatIds) {
                            iterator.remove()
                        }
                    }
                }
            }
        }
    }

    private fun countCurrentTurnToolsForActiveChats(
        activeChatIds: Set<String>,
        countMap: Map<String, Int>
    ): Int {
        return activeChatIds.sumOf { chatId -> countMap[chatId] ?: 0 }
    }

    private fun setupCrossSessionSync() {
        ChatRuntimeSlot.values().forEach { slot ->
            val history = getCore(slot).getChatHistoryDelegate()
            history.liveMessage = { chat, timestamp -> liveMessages[chat to timestamp] }
            history.onMessagePersisted = { chat, message ->
                val key = chat to message.timestamp
                if (message.contentStream == null) liveMessages.remove(key) else liveMessages[key] = message
                ChatRuntimeSlot.values().filter { it != slot }.forEach { peer ->
                    runtimeScope.launch {
                        getCore(peer).getChatHistoryDelegate().displayPersistedMessage(chat, message)
                    }
                }
            }
        }
        registerChatSelectionSync(
            sourceSlot = ChatRuntimeSlot.MAIN,
            targetSlot = ChatRuntimeSlot.FLOATING
        )
        registerTurnSync(
            sourceSlot = ChatRuntimeSlot.MAIN,
            targetSlot = ChatRuntimeSlot.FLOATING
        )
        registerTurnSync(
            sourceSlot = ChatRuntimeSlot.FLOATING,
            targetSlot = ChatRuntimeSlot.MAIN
        )
    }

    /** Stop is a conversation action; closing a UI is not. */
    fun cancelMessage(chatId: String) {
        cores.values.forEach { it.cancelMessage(chatId) }
    }

    fun replyFromNotification(intent: Intent, text: String) {
        val chat = intent.getStringExtra(ChatNotificationActions.CHAT_ID)?.takeIf { it.isNotBlank() } ?: return
        fun failed(reason: String) {
            com.ai.assistance.operit.util.BugNotebook.capture(appContext, "Notification", "通知回复未完成",
                detail = reason, chat = chat, repairContext = text)
            ChatNotificationActions.status(appContext, intent, text, "处理未完成：$reason")
        }
        ChatNotificationActions.status(appContext, intent, text, "正在发送…")
        runtimeScope.launch {
            try {
                check(com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(appContext).chatExists(chat)) { "聊天已不存在" }
                // The window can close at any time. Wait in the application scope, not the receiver/UI.
                cores.values.forEach { it.getMessageProcessingDelegate().awaitIdleForChat(chat) }
                getCore(ChatRuntimeSlot.MAIN).sendUserMessage(chatIdOverride = chat, messageTextOverride = text,
                    turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(notificationReply = true,
                        acceptedAttachments = emptyList(), notifyReply = true,
                        onUserMessagePersisted = { ChatNotificationActions.status(appContext, intent, text, "消息已保存") },
                        onUserMessageRejected = ::failed))
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { failed(failure.message ?: "发送失败") }
        }
    }

    private fun registerTurnSync(
        sourceSlot: ChatRuntimeSlot,
        targetSlot: ChatRuntimeSlot
    ) {
        val sourceCore = getCore(sourceSlot)
        val targetCore = getCore(targetSlot)

        sourceCore.setAdditionalOnTurnComplete { chatId, inputTokens, outputTokens, windowSize ->
            if (chatId.isNullOrBlank()) {
                return@setAdditionalOnTurnComplete
            }
            if (targetCore.currentChatId.value != chatId) {
                return@setAdditionalOnTurnComplete
            }

            runtimeScope.launch {
                try {
                    targetCore.reloadChatMessagesSmart(chatId)
                    targetCore.getTokenStatisticsDelegate()
                        .setTokenCounts(chatId, inputTokens, outputTokens, windowSize)
                    AppLogger.d(
                        TAG,
                        "跨 Session smart 同步完成: $sourceSlot -> $targetSlot, chatId=$chatId, input=$inputTokens, output=$outputTokens, window=$windowSize"
                    )
                } catch (e: Exception) {
                    AppLogger.e(
                        TAG,
                        "跨 Session smart 同步失败: $sourceSlot -> $targetSlot, chatId=$chatId",
                        e
                    )
                }
            }
        }
    }

    fun syncMainChatSelectionToFloating(chatId: String) {
        if (chatId.isBlank()) return
        syncChatSelection(
            sourceSlot = ChatRuntimeSlot.MAIN,
            targetSlot = ChatRuntimeSlot.FLOATING,
            chatId = chatId
        )
    }

    private fun registerChatSelectionSync(
        sourceSlot: ChatRuntimeSlot,
        targetSlot: ChatRuntimeSlot
    ) {
        val sourceCore = getCore(sourceSlot)

        runtimeScope.launch {
            sourceCore.currentChatId
                .collect { chatId ->
                    if (chatId.isNullOrBlank()) {
                        return@collect
                    }
                    syncChatSelection(sourceSlot, targetSlot, chatId)
                }
        }
    }

    private fun syncChatSelection(
        sourceSlot: ChatRuntimeSlot,
        targetSlot: ChatRuntimeSlot,
        chatId: String
    ) {
        val targetCore = getCore(targetSlot)
        if (targetCore.currentChatId.value == chatId) {
            return
        }

        try {
            targetCore.switchChatLocal(chatId)
            AppLogger.d(
                TAG,
                "跨 Session 当前聊天同步: $sourceSlot -> $targetSlot, chatId=$chatId"
            )
        } catch (e: Exception) {
            AppLogger.e(
                TAG,
                "跨 Session 当前聊天同步失败: $sourceSlot -> $targetSlot, chatId=$chatId",
                e
            )
        }
    }

    companion object {
        private const val TAG = "ChatRuntimeHolder"
        private const val DEFAULT_CHAT_KEY = "__DEFAULT_CHAT__"

        @Volatile
        private var instance: ChatRuntimeHolder? = null

        /** Status observation must not instantiate a chat service or start work. */
        internal fun activeChatsIfCreated(): Set<String> = instance?.cores?.values
            ?.flatMap { it.activeStreamingChatIds.value }?.toSet().orEmpty()

        fun getInstance(context: Context): ChatRuntimeHolder {
            return instance ?: synchronized(this) {
                instance ?: ChatRuntimeHolder(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
