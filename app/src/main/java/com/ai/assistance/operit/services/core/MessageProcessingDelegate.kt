package com.ai.assistance.operit.services.core

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.chat.logMessageTiming
import com.ai.assistance.operit.core.chat.messageTimingNow
import com.ai.assistance.operit.core.companion.DecisionCapture
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.agent.PhoneAgentJobRegistry
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.stats.ChatTurnUsage
import com.ai.assistance.operit.data.stats.ChatUsageEvidence
import com.ai.assistance.operit.data.model.InputProcessingState as EnhancedInputProcessingState
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.TextStreamEventCarrier
import com.ai.assistance.operit.util.stream.TextStreamEventType
import com.ai.assistance.operit.util.stream.TextStreamRevisionTracker
import com.ai.assistance.operit.util.TtsSegmenter
import com.ai.assistance.operit.util.WaifuMessageProcessor
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.WaifuPreferences
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.ui.features.chat.webview.workspace.WorkspaceBackupManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.ai.assistance.operit.core.tools.ToolProgressBus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** 委托类，负责处理消息处理相关功能 */
class MessageProcessingDelegate(
        private val context: Context,
        private val coroutineScope: CoroutineScope,
        private val getEnhancedAiService: () -> EnhancedAIService?,
        private val getFullChatHistory: suspend (String) -> List<ChatMessage>,
        private val getRuntimeChatHistory: suspend (String) -> List<ChatMessage>,
        private val hasUserMessage: suspend (String) -> Boolean,
        private val persistMessage: suspend (String, ChatMessage, ChatHistoryManager.TurnWrite) -> ChatMessage?,
        private val saveCurrentChat: suspend () -> Unit,
        private val showErrorMessage: (String) -> Unit,
        private val updateChatTitle: (chatId: String, title: String) -> Unit,
        private val getChatTitle: (chatId: String) -> String?,
        private val onTurnComplete:
            suspend (chatId: String?, service: EnhancedAIService, nextWindowSize: Long?, turnOptions: ChatTurnOptions) -> Unit,
        private val onTokenLimitExceeded: suspend (
            chatId: String?,
            roleCardId: String?,
            isGroupOrchestrationTurn: Boolean,
            groupParticipantNamesText: String?
        ) -> Unit,
        // 添加自动朗读相关的回调
        private val getIsAutoReadEnabled: () -> Boolean,
        private var speakMessageHandler: (String, Boolean) -> Unit,
        private val onTurnTokensCaptured: (String?, EnhancedAIService.TurnTokenSnapshot) -> Unit = { _, _ -> },
        private val onContextWindowEstimated: (String?, Long) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "MessageProcessingDelegate"
        private const val STREAM_SCROLL_THROTTLE_MS = 200L
        private const val STREAM_PERSIST_INTERVAL_MS = 1000L
        private const val AUTO_READ_PREVIEW_MAX = 48

        internal suspend fun collectResponseReaders(block: suspend CoroutineScope.() -> Unit): Throwable? = try {
            // A try around a root launch's body does not contain failures from its children.
            // Join/cancel every reader inside this scope before returning the failure to the turn.
            coroutineScope { block() }
            null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure
        }

        internal fun requireSuccessfulResponse(vararg streams: SharedStream<*>) {
            // Text-only observers intentionally do not throw. The owning send operation must
            // inspect the recorded cause before publishing any completion callbacks.
            streams.firstNotNullOfOrNull { it.completionCause }?.let { throw it }
        }

        internal fun completeInterruptedMessage(
            streamingMessage: ChatMessage,
            finalContent: String,
            snapshot: TurnCancellationSnapshot?,
            completedAt: Long,
        ): ChatMessage {
            val messageWithMetrics =
                snapshot?.let { stats ->
                    streamingMessage.copy(
                        inputTokens = stats.inputTokens,
                        outputTokens = stats.outputTokens,
                        cachedInputTokens = stats.cachedInputTokens,
                        sentAt = stats.sentAt.takeIf { it > 0L } ?: streamingMessage.sentAt,
                        outputDurationMs = stats.outputDurationMs,
                        waitDurationMs = stats.waitDurationMs,
                    )
                } ?: streamingMessage
            return messageWithMetrics.copy(
                content = finalContent,
                contentStream = null,
                completedAt = completedAt,
            )
        }
    }



    private fun fallbackConversationTitle(userText: String, attachments: List<AttachmentInfo>): String {
        return attachments.firstOrNull()?.fileName?.trim()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.new_conversation)
    }

    private fun launchConversationTitleGeneration(
        chatId: String,
        userText: String,
        attachments: List<AttachmentInfo>,
        fallbackTitle: String
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val generatedTitle = EnhancedAIService.getChatInstance(context, chatId)
                    .generateConversationTitle(
                        userText = userText,
                        attachmentFileNames = attachments.map { it.fileName }
                    )
                    .trim()
                if (generatedTitle.isNotBlank() && getChatTitle(chatId) == fallbackTitle) {
                    updateChatTitle(chatId, generatedTitle)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "生成对话标题失败", e)
            }
        }
    }

    private fun speechPreview(text: String): String {
        return text.replace("\n", "\\n").take(AUTO_READ_PREVIEW_MAX)
    }

    // 角色卡管理器
    private val characterCardManager = CharacterCardManager.getInstance(context)
    
    // 模型配置管理器
    private val modelConfigManager = ModelConfigManager(context)
    
    // 功能配置管理器，用于获取正确的模型配置ID
    private val functionalConfigManager = FunctionalConfigManager(context)

    private val _userMessage = MutableStateFlow(TextFieldValue(""))
    val userMessage: StateFlow<TextFieldValue> = _userMessage.asStateFlow()
    private val userMessageDraftsByChatId = ConcurrentHashMap<String, TextFieldValue>()
    @Volatile
    private var activeDraftChatId: String? = null

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _activeStreamingChatIds = MutableStateFlow<Set<String>>(emptySet())
    val activeStreamingChatIds: StateFlow<Set<String>> = _activeStreamingChatIds.asStateFlow()

    private val _inputProcessingStateByChatId =
        MutableStateFlow<Map<String, EnhancedInputProcessingState>>(emptyMap())
    val inputProcessingStateByChatId: StateFlow<Map<String, EnhancedInputProcessingState>> =
        _inputProcessingStateByChatId.asStateFlow()

    private val _scrollToBottomEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val scrollToBottomEvent = _scrollToBottomEvent.asSharedFlow()

    private val _nonFatalErrorEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val nonFatalErrorEvent = _nonFatalErrorEvent.asSharedFlow()

    /**
     * Publish host-side hook notices through the same stream used by AI retry messages.
     * This keeps prompt-hook timeout feedback visible in the floating chat Toast host instead of
     * creating a second notification channel from the synchronous hook bridge.
     */
    fun reportNonFatalError(message: String) {
        if (message.isBlank()) {
            return
        }
        coroutineScope.launch {
            _nonFatalErrorEvent.emit(message)
        }
    }

    private val _turnCompleteCounterByChatId = MutableStateFlow<Map<String, Long>>(emptyMap())
    val turnCompleteCounterByChatId: StateFlow<Map<String, Long>> =
        _turnCompleteCounterByChatId.asStateFlow()
    private val _currentTurnToolInvocationCountByChatId =
        MutableStateFlow<Map<String, Int>>(emptyMap())
    val currentTurnToolInvocationCountByChatId: StateFlow<Map<String, Int>> =
        _currentTurnToolInvocationCountByChatId.asStateFlow()

    private suspend fun addMessageToChat(chatId: String, message: ChatMessage,
                                         write: ChatHistoryManager.TurnWrite = ChatHistoryManager.TurnWrite.MESSAGE): ChatMessage? =
        persistMessage(chatId, message, write)

    private data class ActiveStreamingTurn(
        val message: ChatMessage,
        val roleCardId: String?,
        val segmentedMessages: MutableList<ChatMessage>? = null,
        val userMessageId: Long? = null,
        @Volatile var assistantMessageId: Long? = null,
    )

    // 当前活跃的AI响应流
    private data class ChatRuntime(
        var sendJob: Job? = null,
        var windowEstimateJob: Job? = null,
        var responseStream: SharedStream<String>? = null,
        // 取消收尾必须持有运行态对象；Room 不保存 contentStream，重载后无法识别当前流消息。
        var activeStreamingTurn: ActiveStreamingTurn? = null,
        var streamCollectionJob: Job? = null,
        var stateCollectionJob: Job? = null,
        @Volatile var currentTurnOptions: ChatTurnOptions = ChatTurnOptions(),
        @Volatile var unclaimedInput: Pair<String, String>? = null,
        var requestSentAt: Long = 0L,
        var requestStartElapsed: Long = 0L,
        var firstResponseElapsed: Long? = null,
        val turnSequence: AtomicLong = AtomicLong(0L),
        @Volatile var activeTurnId: Long = 0L,
        val cancellationMutex: Mutex = Mutex(),
        @Volatile var cancellationInProgress: Boolean = false,
        val isLoading: MutableStateFlow<Boolean> = MutableStateFlow(false)
    )

    private val chatRuntimes = ConcurrentHashMap<String, ChatRuntime>()
    private val lastScrollEmitMsByChatKey = ConcurrentHashMap<String, AtomicLong>()
    private val suppressIdleCompletedStateByChatId = ConcurrentHashMap<String, Long>()
    private val pendingAsyncSummaryUiByChatId = ConcurrentHashMap<String, Boolean>()
    private val summaryTurnGate = com.ai.assistance.operit.core.chat.SummaryTurnGate()

    suspend fun awaitSummaryForChat(chatId: String) = summaryTurnGate.awaitAvailable(chatId)
    suspend fun awaitIdleForChat(chatId: String) {
        runtimeFor(chatId).isLoading.first { !it }
        runtimeFor(chatId).cancellationMutex.withLock { }
        awaitSummaryForChat(chatId)
    }

    private fun claimTurn(chatId: String): Boolean = summaryTurnGate.startTurnIfAllowed(chatId) {
        val runtime = runtimeFor(chatId)
        if (runtime.isLoading.value || runtime.cancellationInProgress) false else {
            runtime.windowEstimateJob?.cancel()
            runtime.windowEstimateJob = null
            runtime.isLoading.value = true
            true
        }
    }

    suspend fun <T> withSummaryAfterTurn(chatId: String, block: suspend () -> T): T =
        summaryTurnGate.afterTurn(chatId, awaitTurn = {
            val runtime = runtimeFor(chatId)
            // Join includes final text, tool results, metrics and persistence, not just stream end.
            runtime.sendJob?.join()
            runtime.isLoading.first { !it }
        }, summarize = {
            runtimeFor(chatId).windowEstimateJob?.cancelAndJoin()
            runtimeFor(chatId).windowEstimateJob = null
            block()
        })


    private fun chatKey(chatId: String?): String = chatId ?: "__DEFAULT_CHAT__"

    private fun tryEmitScrollToBottomThrottled(chatId: String?) {
        val key = chatKey(chatId)
        val now = System.currentTimeMillis()
        val last = lastScrollEmitMsByChatKey.getOrPut(key) { AtomicLong(0L) }
        val prev = last.get()
        if (now - prev >= STREAM_SCROLL_THROTTLE_MS && last.compareAndSet(prev, now)) {
            _scrollToBottomEvent.tryEmit(Unit)
        }
    }

    private fun forceEmitScrollToBottom(chatId: String?) {
        val key = chatKey(chatId)
        lastScrollEmitMsByChatKey.getOrPut(key) { AtomicLong(0L) }.set(System.currentTimeMillis())
        _scrollToBottomEvent.tryEmit(Unit)
    }

    private fun runtimeFor(chatId: String?): ChatRuntime {
        val key = chatKey(chatId)
        return chatRuntimes[key] ?: ChatRuntime().also { chatRuntimes[key] = it }
    }

    private fun updateGlobalLoadingState() {
        val anyLoading = chatRuntimes.values.any { it.isLoading.value }
        val activeChatIds = chatRuntimes
            .filter { (_, runtime) -> runtime.isLoading.value }
            .keys
            .filter { it != "__DEFAULT_CHAT__" }
            .toSet()

        _activeStreamingChatIds.value = activeChatIds
        _isLoading.value = anyLoading
    }

    private fun isTerminalInputState(state: EnhancedInputProcessingState): Boolean {
        return state is EnhancedInputProcessingState.Idle ||
            state is EnhancedInputProcessingState.Completed
    }

    private fun setChatInputProcessingState(chatId: String?, state: EnhancedInputProcessingState) {
        if (chatId != null &&
            runtimeFor(chatId).isLoading.value &&
            isTerminalInputState(state)
        ) {
            return
        }
        if (chatId != null && suppressIdleCompletedStateByChatId.containsKey(chatId)) {
            if (isTerminalInputState(state)) {
                val suppressedAt = suppressIdleCompletedStateByChatId[chatId] ?: 0L
                if (System.currentTimeMillis() - suppressedAt < 60_000L) {
                    return
                }
                // Suppress expired (>60s); clear it and allow state transition
                suppressIdleCompletedStateByChatId.remove(chatId)
                AppLogger.w(TAG, "Suppress expired for chat $chatId, forcing Idle")
            }
        }
        if (state !is EnhancedInputProcessingState.ExecutingTool &&
            state !is EnhancedInputProcessingState.Summarizing
        ) {
            ToolProgressBus.clear()
        }
        val key = chatKey(chatId)
        val map = _inputProcessingStateByChatId.value.toMutableMap()
        map[key] = state
        _inputProcessingStateByChatId.value = map
    }

    fun setSuppressIdleCompletedStateForChat(chatId: String, suppress: Boolean) {
        if (suppress) {
            suppressIdleCompletedStateByChatId[chatId] = System.currentTimeMillis()
        } else {
            suppressIdleCompletedStateByChatId.remove(chatId)
        }
    }

    fun setPendingAsyncSummaryUiForChat(chatId: String, pending: Boolean) {
        if (pending) {
            pendingAsyncSummaryUiByChatId[chatId] = true
        } else {
            pendingAsyncSummaryUiByChatId.remove(chatId)
        }
    }

    fun setInputProcessingStateForChat(chatId: String, state: EnhancedInputProcessingState) {
        setChatInputProcessingState(chatId, state)
    }

    suspend fun buildUserMessageContentForGroupOrchestration(
        messageText: String,
        attachments: List<AttachmentInfo>,
        workspacePath: String?,
        workspaceEnv: String?,
        replyToMessage: ChatMessage?,
        chatId: String? = null,
        memberId: String
    ): String = withContext(Dispatchers.IO + com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(memberId)) {
        val totalStartTime = messageTimingNow()
        characterCardManager.ensureIndependentSettings(memberId)
        val mediaConfig = if (attachments.isEmpty()) null else {
            val configId = requireNotNull(characterCardManager.getCharacterCard(memberId).chatModelConfigId) {
                "发送附件前请为首位成员选择模型，以确定附件处理方式"
            }
            modelConfigManager.getModelConfigFlow(configId).first()
        }
        val enableDirectImageProcessing = mediaConfig?.enableDirectImageProcessing == true
        val enableDirectFileProcessing = mediaConfig?.apiProviderType == ApiProviderType.OPENAI_CODEX && enableDirectImageProcessing
        val enableDirectAudioProcessing = mediaConfig?.enableDirectAudioProcessing == true
        val enableDirectVideoProcessing = mediaConfig?.enableDirectVideoProcessing == true

        val finalMessageContent = AIMessageManager.buildUserMessageContent(
            context = context,
            messageText = messageText,
            attachments = attachments,
            workspacePath = workspacePath,
            workspaceEnv = workspaceEnv,
            replyToMessage = replyToMessage,
            enableDirectImageProcessing = enableDirectImageProcessing,
            enableDirectFileProcessing = enableDirectFileProcessing,
            enableDirectAudioProcessing = enableDirectAudioProcessing,
            enableDirectVideoProcessing = enableDirectVideoProcessing,
            chatId = chatId,
            roleCardId = memberId,
            onHookTimeout = { pluginIdentifier ->
                reportNonFatalError(
                    context.getString(
                        R.string.toolpkg_hook_timeout_continue_sending_with_plugin,
                        pluginIdentifier
                    )
                )
            }
        )
        logMessageTiming(
            stage = "delegate.groupOrchestration.buildUserMessageContent",
            startTimeMs = totalStartTime,
            details = "attachments=${attachments.size}, memberId=$memberId, finalLength=${finalMessageContent.length}"
        )
        finalMessageContent
    }

    fun getResponseStream(chatId: String): SharedStream<String>? {
        return chatRuntimes[chatKey(chatId)]?.responseStream
    }

    private fun resolveFinalContent(aiMessage: ChatMessage): String {
        val sharedStream = aiMessage.contentStream as? SharedStream<String>
        val replayChunks = sharedStream?.replayCache
        val eventCarrier = aiMessage.contentStream as? TextStreamEventCarrier

        return if (eventCarrier?.eventChannel?.replayCache?.isNotEmpty() == true) {
            aiMessage.content
        } else if (!replayChunks.isNullOrEmpty()) {
            replayChunks.joinToString(separator = "")
        } else {
            aiMessage.content
        }
    }

    private fun ChatMessage.withTurnMetrics(
        inputTokens: Long,
        outputTokens: Long,
        cachedInputTokens: Long,
        sentAt: Long,
        outputDurationMs: Long,
        waitDurationMs: Long
    ): ChatMessage {
        return copy(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens,
            sentAt = sentAt,
            outputDurationMs = outputDurationMs,
            waitDurationMs = waitDurationMs
        )
    }

    internal data class TurnCancellationSnapshot(
        val inputTokens: Long,
        val outputTokens: Long,
        val cachedInputTokens: Long,
        val sentAt: Long,
        val outputDurationMs: Long,
        val waitDurationMs: Long,
        val usage: ChatTurnUsage? = null,
    )

    private fun readCurrentTurnCancellationSnapshot(chatId: String): TurnCancellationSnapshot? {
        val service =
            EnhancedAIService.getChatInstance(context, chatId)
                ?: getEnhancedAiService()
                ?: return null
        val runtime = runtimeFor(chatId)
        return runCatching {
            val usage = service.chatUsageIncludingActive()
            val sentAt = runtime.requestSentAt
            val firstResponseElapsed = runtime.firstResponseElapsed
            val waitDurationMs =
                if (runtime.requestStartElapsed > 0L && firstResponseElapsed != null) {
                    (firstResponseElapsed - runtime.requestStartElapsed).coerceAtLeast(0L)
                } else {
                    0L
                }
            val outputDurationMs =
                if (firstResponseElapsed != null) {
                    (messageTimingNow() - firstResponseElapsed).coerceAtLeast(0L)
                } else {
                    0L
                }
            TurnCancellationSnapshot(
                inputTokens = usage.input,
                outputTokens = usage.output,
                cachedInputTokens = usage.messageCache,
                usage = usage,
                sentAt = sentAt,
                outputDurationMs = outputDurationMs,
                waitDurationMs = waitDurationMs,
            )
        }.onFailure {
            AppLogger.w(TAG, "读取取消请求的统计快照失败", it)
        }.getOrNull()
    }

    private suspend fun detachStreamingAiMessage(
        chatId: String,
        activeTurn: ActiveStreamingTurn,
        snapshot: TurnCancellationSnapshot? = null,
        completedAt: Long = System.currentTimeMillis(),
    ) {
        val streamingMessage = activeTurn.message
        val finalContent = resolveFinalContent(streamingMessage)
        streamingMessage.content = finalContent
        val finalMessage =
            completeInterruptedMessage(
                streamingMessage = streamingMessage,
                finalContent = finalContent,
                snapshot = snapshot,
                completedAt = completedAt,
            ).copy(persistedMessageId = activeTurn.assistantMessageId)
        val messages = getRuntimeChatHistory(chatId)
        snapshot?.usage?.let { ChatUsageEvidence.save(context, chatId, finalMessage.sentAt, it) }
        // Cancellation can come from a different service job or another window.
        withContext(Dispatchers.Main + com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(activeTurn.roleCardId)) {
            snapshot?.let { stats ->
                val matchingUserMessage =
                    messages.firstOrNull { message ->
                        activeTurn.userMessageId != null && message.persistedMessageId == activeTurn.userMessageId &&
                            message.sender == "user" &&
                            message.sentAt == (stats.sentAt.takeIf { it > 0L } ?: streamingMessage.sentAt)
                    }
                if (matchingUserMessage != null) {
                    addMessageToChat(
                        chatId,
                        matchingUserMessage.withTurnMetrics(
                            inputTokens = stats.inputTokens,
                            outputTokens = stats.outputTokens,
                            cachedInputTokens = stats.cachedInputTokens,
                            sentAt = stats.sentAt.takeIf { it > 0L } ?: matchingUserMessage.sentAt,
                            outputDurationMs = stats.outputDurationMs,
                            waitDurationMs = stats.waitDurationMs,
                        ),
                        ChatHistoryManager.TurnWrite.METRICS,
                    )
                }
            }
            val segmentedMessages = activeTurn.segmentedMessages
            if (segmentedMessages == null) {
                // No public output means there is no assistant message to preserve. In
                // particular, a rejected request must not create a completed empty bubble.
                if (finalContent.isNotBlank() || activeTurn.assistantMessageId != null) {
                    addMessageToChat(chatId, finalMessage, if (completedAt == 0L)
                        ChatHistoryManager.TurnWrite.INTERRUPTED else ChatHistoryManager.TurnWrite.MESSAGE)
                }
            } else {
                segmentedMessages.forEach { segmentMessage ->
                    addMessageToChat(
                        chatId,
                        segmentMessage.copy(
                            inputTokens = finalMessage.inputTokens,
                            outputTokens = finalMessage.outputTokens,
                            cachedInputTokens = finalMessage.cachedInputTokens,
                            sentAt = finalMessage.sentAt,
                            outputDurationMs = finalMessage.outputDurationMs,
                            waitDurationMs = finalMessage.waitDurationMs,
                            completedAt = completedAt,
                        ),
                        ChatHistoryManager.TurnWrite.METRICS,
                    )
                }
            }
        }
    }

    private suspend fun cancelMessageInternal(
        chatId: String,
        keepPartialResponse: Boolean,
        expectedTurnId: Long? = null,
    ) {
        val chatRuntime = runtimeFor(chatId)
        chatRuntime.cancellationMutex.withLock {
            val turnId = expectedTurnId ?: chatRuntime.activeTurnId
            if (chatRuntime.activeTurnId != turnId) return@withLock
            chatRuntime.windowEstimateJob?.cancel()
            chatRuntime.windowEstimateJob = null
            if (!chatRuntime.isLoading.value) {
                return@withLock
            }

            chatRuntime.cancellationInProgress = true
            val currentTurnOptions = chatRuntime.currentTurnOptions
            val unclaimedInput = chatRuntime.unclaimedInput
            val activeTurn =
                if (keepPartialResponse) chatRuntime.activeStreamingTurn else null
            val cancellationSnapshot =
                if (keepPartialResponse) readCurrentTurnCancellationSnapshot(chatId) else null
            val jobsToCancel =
                linkedSetOf<Job>().apply {
                    chatRuntime.sendJob?.let { add(it) }
                    chatRuntime.stateCollectionJob?.let { add(it) }
                    chatRuntime.streamCollectionJob?.let { add(it) }
                }

            try {
                clearCurrentTurnToolInvocationCount(chatId)
        // Safety: clear any lingering suppress flag when this turn's runtime is cleaned up.
        suppressIdleCompletedStateByChatId.remove(chatId)
                AIMessageManager.cancelOperation(chatId)

                jobsToCancel.forEach { job -> job.cancel() }
                jobsToCancel.forEach { job ->
                    try {
                        job.join()
                    } catch (_: kotlinx.coroutines.CancellationException) {
                    }
                }

                // A stopped lazy send might never have entered the IO worker. Only
                // retire its own still-queued input, never a receipt another turn owns.
                unclaimedInput?.let { (owner, id) ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        try {
                            com.ai.assistance.operit.core.companion.SubjectMessageInbox(context)
                                .rejectQueued(owner, chatId, id, "发送已取消")
                        } catch (failure: Exception) {
                            AppLogger.e(TAG, "取消发送时无法确认待领取输入状态", failure)
                        }
                    }
                }
                if (activeTurn != null) {
                    detachStreamingAiMessage(
                        chatId = chatId,
                        activeTurn = activeTurn,
                        snapshot = cancellationSnapshot,
                    )
                }

                if (currentTurnOptions.persistTurn) {
                    withContext(Dispatchers.IO) { saveCurrentChat() }
                }
            } finally {
                chatRuntime.cancellationInProgress = false
                if (chatRuntime.activeTurnId == turnId) {
                    chatRuntime.sendJob = null
                    chatRuntime.stateCollectionJob = null
                    chatRuntime.streamCollectionJob = null
                    chatRuntime.responseStream = null
                    chatRuntime.activeStreamingTurn = null
                    chatRuntime.currentTurnOptions = ChatTurnOptions()
                    chatRuntime.requestSentAt = 0L
                    chatRuntime.requestStartElapsed = 0L
                    chatRuntime.firstResponseElapsed = null
                    chatRuntime.isLoading.value = false
                    updateGlobalLoadingState()
                    setChatInputProcessingState(chatId, EnhancedInputProcessingState.Idle)
                }
            }
        }
    }

    fun cancelMessage(chatId: String) {
        cancelMessageAndWait(chatId)
    }

    internal fun cancelWakeAndWait(chatId: String, wake: ChatTurnOptions): Job? {
        val runtime = runtimeFor(chatId)
        val turnId = runtime.activeTurnId
        if (!wake.proactiveWake || runtime.currentTurnOptions !== wake) return null
        return cancelMessageAndWait(chatId, turnId)
    }

    internal fun cancelCallAndWait(chatId: String, completion: (String) -> Unit): Job? {
        val runtime = runtimeFor(chatId)
        val turnId = runtime.activeTurnId
        if (runtime.currentTurnOptions.onVoiceCallComplete !== completion) return null
        return cancelMessageAndWait(chatId, turnId)
    }

    fun cancelMessageAndWait(chatId: String): Job =
        cancelMessageAndWait(chatId, runtimeFor(chatId).activeTurnId)

    private fun cancelMessageAndWait(chatId: String, expectedTurnId: Long): Job {
        return coroutineScope.launch(Dispatchers.IO) {
            cancelMessageInternal(
                chatId = chatId,
                keepPartialResponse = true,
                expectedTurnId = expectedTurnId,
            )
        }
    }

    suspend fun cancelMessageForDestructiveMutation(chatId: String) {
        cancelMessageInternal(chatId, keepPartialResponse = false)
    }

    init {
        AppLogger.d(TAG, "MessageProcessingDelegate初始化: 创建滚动事件流")
    }

    fun setActiveDraftChat(chatId: String?) {
        val previousChatId = activeDraftChatId
        if (previousChatId == chatId) {
            return
        }

        val currentValue = _userMessage.value
        if (previousChatId != null) {
            saveUserMessageDraft(previousChatId, currentValue)
        }

        activeDraftChatId = chatId
        if (chatId == null) {
            _userMessage.value = TextFieldValue("")
            return
        }

        val savedDraft = userMessageDraftsByChatId[chatId]
        if (savedDraft != null) {
            _userMessage.value = savedDraft
            return
        }

        if (previousChatId == null && currentValue.text.isNotEmpty()) {
            saveUserMessageDraft(chatId, currentValue)
            _userMessage.value = currentValue
            return
        }

        _userMessage.value = TextFieldValue("")
    }

    fun updateUserMessage(message: String) {
        setUserMessageDraft(TextFieldValue(message))
    }

    fun updateUserMessage(value: TextFieldValue) {
        setUserMessageDraft(value)
    }

    private fun setUserMessageDraft(value: TextFieldValue) {
        _userMessage.value = value
        val chatId = activeDraftChatId
        if (chatId != null) {
            saveUserMessageDraft(chatId, value)
        }
    }

    private fun saveUserMessageDraft(chatId: String, value: TextFieldValue) {
        if (value.text.isEmpty()) {
            userMessageDraftsByChatId.remove(chatId)
            return
        }

        userMessageDraftsByChatId[chatId] = value
    }

    fun clearUserMessageDraft(chatId: String) {
        userMessageDraftsByChatId.remove(chatId)
        if (activeDraftChatId == chatId) {
            _userMessage.value = TextFieldValue("")
        }
    }

    fun scrollToBottom() {
        _scrollToBottomEvent.tryEmit(Unit)
    }

    fun getTurnCompleteCounter(chatId: String): Long {
        return _turnCompleteCounterByChatId.value[chatId] ?: 0L
    }

    fun isChatLoading(chatId: String): Boolean {
        return runtimeFor(chatId).isLoading.value
    }

    fun setSpeakMessageHandler(handler: (String, Boolean) -> Unit) {
        speakMessageHandler = handler
    }

    private fun resetCurrentTurnToolInvocationCount(chatId: String) {
        val updated = _currentTurnToolInvocationCountByChatId.value.toMutableMap()
        updated[chatId] = 0
        _currentTurnToolInvocationCountByChatId.value = updated
    }

    private fun incrementCurrentTurnToolInvocationCount(chatId: String) {
        val updated = _currentTurnToolInvocationCountByChatId.value.toMutableMap()
        updated[chatId] = (updated[chatId] ?: 0) + 1
        _currentTurnToolInvocationCountByChatId.value = updated
    }

    private fun clearCurrentTurnToolInvocationCount(chatId: String) {
        val updated = _currentTurnToolInvocationCountByChatId.value.toMutableMap()
        updated.remove(chatId)
        _currentTurnToolInvocationCountByChatId.value = updated
    }

    /** Save original platform input before model selection, persona injection or compression.
     * Until a production Engine protocol is agreed, this produces a receipt, never a reply.
     */
    fun sendEngineMessage(
        chatId: String, roleCardId: String, messageTextOverride: String?,
        attachments: List<AttachmentInfo>, group: Boolean, suppressUser: Boolean,
        turnOptions: ChatTurnOptions, replyTo: ChatMessage? = null
    ) {
        val raw = messageTextOverride ?: _userMessage.value.text
        val runtime = runtimeFor(chatId)
        if (!claimTurn(chatId)) {
            turnOptions.onUserMessageRejected?.invoke("当前会话正在使用")
            return
        }
        val turnId = runtime.turnSequence.incrementAndGet()
        runtime.activeTurnId = turnId
        runtime.currentTurnOptions = turnOptions
        updateGlobalLoadingState()
        setChatInputProcessingState(chatId, EnhancedInputProcessingState.Processing("正在保存引擎窗口事件"))
        var accepted = false
        val job = coroutineScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                check(attachments.isEmpty() && turnOptions.voiceCallAudioPath == null && turnOptions.voiceCallVisualPath == null) {
                    "引擎附件、音频和视频协议尚未接通，内容未发送"
                }
                val kind = when {
                    turnOptions.voiceCallEnded -> "call.${checkNotNull(turnOptions.voiceCallOutcome).name.lowercase()}"
                    turnOptions.voiceCall -> "call.input"
                    turnOptions.proactiveWake -> "helper.wake_requested"
                    group -> "group.turn_requested"
                    else -> "message.user"
                }
                val payload = org.json.JSONObject().put("text", raw).put("origin", when {
                    group -> "software_group_dispatch"
                    turnOptions.voiceCallEnded || turnOptions.voiceCallEvent || turnOptions.voiceCallDecision ||
                        turnOptions.voiceCallObservation || turnOptions.voiceCallSilence || turnOptions.proactiveWake -> "software_event"
                    else -> "user"
                })
                if (turnOptions.voiceCall || turnOptions.voiceCallEnded) {
                    payload.put("call", org.json.JSONObject()
                        .put("outcome", turnOptions.voiceCallOutcome?.name ?: org.json.JSONObject.NULL)
                        .put("typed", turnOptions.voiceCallTyped).put("observation", turnOptions.voiceCallObservation)
                        .put("silence", turnOptions.voiceCallSilence).put("decisionRequest", turnOptions.voiceCallDecision))
                }
                replyTo?.let { payload.put("replyTo", org.json.JSONObject().put("at", it.timestamp)
                    .put("speaker", it.roleName).put("text", it.content)) }
                if (group) payload.put("scope", "group")
                val store = com.ai.assistance.operit.core.engine.EngineWindow(context)
                val eventId = store.enqueue(roleCardId, chatId, kind, payload)
                accepted = true
                if (turnOptions.queuedMessageId != null) turnOptions.onUserMessagePersisted?.invoke()
                if (turnOptions.persistTurn && !suppressUser && !turnOptions.hideUserMessage &&
                    !turnOptions.proactiveWake && !turnOptions.voiceCall && !turnOptions.voiceCallEnded) {
                    addMessageToChat(chatId, ChatMessage(sender = "user", content = raw,
                        roleName = context.getString(R.string.message_role_user),
                        timestamp = ChatMessageTimestampAllocator.next()))
                }
                if (messageTextOverride == null) clearUserMessageDraft(chatId)
                // A durable local receipt exists before attempting the bridge. A failed bridge
                // connection leaves this same event queued; it never invokes a software model.
                store.sync(roleCardId, onlyEvent = eventId)
                setChatInputProcessingState(chatId, EnhancedInputProcessingState.Error(
                    "原话已保存，等待正式引擎协议接通；尚未收到主体回应"))
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                AppLogger.e(TAG, "Engine window submission deferred: ${failure.javaClass.simpleName}")
                setChatInputProcessingState(chatId, EnhancedInputProcessingState.Error(failure.message.orEmpty()))
            } finally {
                cleanupRuntimeAfterSend(chatId, runtime, turnId)
                if (runtime.sendJob === coroutineContext[Job]) runtime.sendJob = null
                turnOptions.onVoiceCallComplete?.invoke("")
                turnOptions.onCompanionComplete?.invoke("")
            }
        }
        runtime.sendJob = job
        if (turnOptions.queuedMessageId != null) job.invokeOnCompletion {
            if (!accepted) turnOptions.onUserMessageRejected?.invoke("未确认保存")
        }
        job.start()
    }

    fun sendUserMessage(
            attachments: List<AttachmentInfo> = emptyList(),
            chatId: String,
            messageTextOverride: String? = null,
            // 群组编排场景：orchestrateGroupConversation 已构建并落库过本轮用户消息，
            // 传入后直接复用该内容，不再走 buildUserMessageContent 重建，
            // 否则输入处理钩子（如额外信息注入插件）会对同一条消息执行两遍
            prebuiltMessageContent: String? = null,
            proxySenderNameOverride: String? = null,
            workspacePath: String? = null,
            workspaceEnv: String? = null,
            promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
            roleCardId: String,
            enableThinking: Boolean = false,
            enableMemoryAutoUpdate: Boolean = true,
            maxTokens: Int,
            tokenUsageThreshold: Double,
            replyToMessage: ChatMessage? = null, // 新增回复消息参数
            isAutoContinuation: Boolean = false, // 标识是否为自动续写
            enableSummary: Boolean = true,
            chatModelConfigIdOverride: String? = null,
            chatModelIndexOverride: Int? = null,
            memorySpaceIdOverride: String? = null,
            suppressUserMessageInHistory: Boolean = false,
            isGroupOrchestrationTurn: Boolean = false,
            groupParticipantNamesText: String? = null,
            turnOptions: ChatTurnOptions = ChatTurnOptions(),
            onHistoryLoaded: ((List<ChatMessage>) -> Unit)? = null
    ) {
        val companionCompletion = CompanionTurnCompletion(
            turnOptions.onCompanionComplete, turnOptions.onCompanionFailure
        )
        fun rejectAcceptedInput(failure: Exception) {
            turnOptions.subjectInboxId?.let { id ->
                try { com.ai.assistance.operit.core.companion.SubjectMessageInbox(context).rejectQueued(roleCardId, chatId, id, failure.message.orEmpty()) }
                catch (storageFailure: Exception) { AppLogger.e(TAG, "Rejected input receipt could not be saved", storageFailure) }
            }
            turnOptions.onUserMessageRejected?.invoke(failure.message.orEmpty())
            companionCompletion.failure(failure)
        }
        check(!com.ai.assistance.operit.core.engine.EngineWindow.associated(context, roleCardId)) {
            "此入口已关联引擎，不能调用软件模型代答"
        }
        val rawMessageText = messageTextOverride ?: _userMessage.value.text
        // 群组编排模式下，允许空消息（后续成员不需要用户消息）
        if (rawMessageText.isBlank() && attachments.isEmpty() && !isAutoContinuation && !isGroupOrchestrationTurn) {
            AppLogger.d(
                TAG,
                "sendUserMessage忽略: 空消息且无附件, chatId=$chatId, autoContinuation=$isAutoContinuation"
            )
            rejectAcceptedInput(IllegalArgumentException("消息为空"))
            return
        }
        val humanInput = !isAutoContinuation && !isGroupOrchestrationTurn &&
            !turnOptions.proactiveWake && !turnOptions.hideUserMessage && !turnOptions.voiceCall &&
            !turnOptions.voiceCallEnded && turnOptions.voiceMessageTimestamp == null && proxySenderNameOverride == null
        val submittedText = try {
            if (humanInput) {
                val access = com.ai.assistance.operit.core.companion.HumanThoughtAccess(context)
                access.submit(rawMessageText, access.enabled(roleCardId))
            } else rawMessageText
        } catch (failure: IllegalArgumentException) {
            rejectAcceptedInput(failure)
            reportNonFatalError(failure.message.orEmpty())
            return
        }
        if (humanInput && submittedText.isBlank() && attachments.isEmpty()) {
            rejectAcceptedInput(IllegalArgumentException("请填写正文回复"))
            reportNonFatalError("请填写正文回复")
            return
        }
        val chatRuntime = runtimeFor(chatId)
        if (!claimTurn(chatId)) {
            turnOptions.onUserMessageRejected?.invoke("AI 正在处理消息，请稍后重试")
            companionCompletion.failure(IllegalStateException("AI 正在处理消息，请稍后重试"))
            AppLogger.w(
                TAG,
                "sendUserMessage忽略: chat正在处理中, chatId=$chatId, roleCardId=$roleCardId, override=${!messageTextOverride.isNullOrBlank()}, suppressUserMessageInHistory=$suppressUserMessageInHistory"
            )
            return
        }
        val turnId = chatRuntime.turnSequence.incrementAndGet()
        chatRuntime.unclaimedInput = turnOptions.subjectInboxId?.let { roleCardId to it }
        chatRuntime.activeTurnId = turnId

        val originalMessageText = submittedText.trim()
        var messageText = originalMessageText
        
        if (messageTextOverride == null) {
            clearUserMessageDraft(chatId)
        }
        resetCurrentTurnToolInvocationCount(chatId)
        chatRuntime.responseStream = null
        chatRuntime.activeStreamingTurn = null
        chatRuntime.isLoading.value = true
        chatRuntime.currentTurnOptions = turnOptions
        updateGlobalLoadingState()
        setChatInputProcessingState(chatId, EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing)))

        val sendJob =
            coroutineScope.launch(
                Dispatchers.IO + com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(roleCardId),
                start = kotlinx.coroutines.CoroutineStart.LAZY
            ) {
            // Reserve the chat synchronously, but never wait for the activity
            // archive lock on Main. No sync, model call or finish before claim.
            turnOptions.subjectInboxId?.let { inboxId ->
                val claimed = try {
                    com.ai.assistance.operit.core.companion.SubjectMessageInbox(context).claim(roleCardId, inboxId)
                } catch (failure: Exception) {
                    AppLogger.e(TAG, "Input dispatch receipt unavailable; no model call started", failure)
                    companionCompletion.failure(failure)
                    reportNonFatalError("消息发送记录未能确认，原输入保留。请检查后重试。")
                    return@launch
                }
                chatRuntime.unclaimedInput = null
                if (!claimed) return@launch
            }
            val sendUserMessageStartTime = messageTimingNow()
            val effectivePersistTurn = turnOptions.persistTurn
            // The call controller owns audible assistant history. Generated text can
            // still be queued in the speaker when an interruption or hangup arrives.
            val callPlayback = turnOptions.voiceCall && turnOptions.onVoiceCallText != null
            val effectiveHideUserMessage = effectivePersistTurn && turnOptions.hideUserMessage
            var userMessageAdded = false
            var playbackUsage: ChatTurnUsage? = null
            lateinit var userMessage: ChatMessage
            lateinit var aiMessage: ChatMessage
            var aiMessageInitialized = false
            val activeChatId = chatId
            var workspaceToolHookSession: WorkspaceBackupManager.WorkspaceToolHookSession? = null
            var serviceForTurnComplete: EnhancedAIService? = null
            var shouldNotifyTurnComplete = false
            var shouldFinalizeInterruptedMessage = false
            var finalInputStateAfterSend: EnhancedInputProcessingState? = null
            var isWaifuModeEnabled = false
            var didStreamAutoRead = false
            val effectiveRoleCardId = roleCardId
            val waifuEmittedMessages = mutableListOf<ChatMessage>()
            var syncWaifuMessageMetricsHandler: (suspend (ChatMessage) -> Unit)? = null
            var requestSentAt = 0L
            var requestStartElapsed = 0L
            var firstResponseElapsed: Long? = null
            var calculateNextWindowSize: (suspend () -> Long?)? = null
            var cancellationToPropagate: kotlinx.coroutines.CancellationException? = null
            var ownedActivity: com.ai.assistance.operit.core.companion.ActivityNotes.Ref? = null
            var toolWasRequested = false
            try {
                coroutineContext.ensureActive()
                if (!com.ai.assistance.operit.data.sync.CloudChatSync.get(context).beforeTurn(effectiveRoleCardId)) {
                    showErrorMessage(context.getString(R.string.cloud_sync_local_turn))
                }
                // 检查这是否是聊天中的第一条用户消息（忽略AI的开场白）
                val isFirstMessage = !hasUserMessage(chatId)
                val titleFallback = if (effectivePersistTurn && isFirstMessage && chatId != null) {
                    fallbackConversationTitle(originalMessageText, attachments).also { fallbackTitle ->
                        updateChatTitle(chatId, fallbackTitle)
                    }
                } else {
                    null
                }

                AppLogger.d(TAG, "开始处理用户消息：附件数量=${attachments.size}")

                // A deferred message may outlive a settings edit. Recheck the original
                // assistant at dispatch, then bind this selection to this turn only.
                val directCall = turnOptions.voiceCall && turnOptions.voiceCallAudioPath != null
                val directVoice = directCall ||
                    com.ai.assistance.operit.util.VoiceCallMessageText.isDirectNote(originalMessageText)
                val voiceRoute = if (directVoice) {
                    check(!isGroupOrchestrationTurn && (directCall || attachments.singleOrNull()?.mimeType == "audio/wav")) {
                        "原声直传需要单助手聊天和完整的录音附件"
                    }
                    com.ai.assistance.operit.api.chat.llmprovider.VoiceNoteInput.resolve(
                        context, effectiveRoleCardId, chatModelConfigIdOverride, chatModelIndexOverride)
                } else null
                val turnConfigId = voiceRoute?.firstId ?: chatModelConfigIdOverride
                val turnModelIndex = voiceRoute?.firstIndex ?: chatModelIndexOverride
                val configId = turnConfigId?.takeIf { it.isNotBlank() }
                    ?: functionalConfigManager.getConfigIdForFunction(FunctionType.CHAT)
                val loadModelConfigStartTime = messageTimingNow()
                val currentModelConfig = modelConfigManager.getModelConfigFlow(configId).first()
                val enableDirectImageProcessing = currentModelConfig.enableDirectImageProcessing
                val enableDirectFileProcessing =
                    currentModelConfig.apiProviderType == ApiProviderType.OPENAI_CODEX &&
                        enableDirectImageProcessing
                if (directVoice) com.ai.assistance.operit.api.chat.llmprovider.VoiceNoteInput.requireDirectAudio(currentModelConfig)
                val enableDirectAudioProcessing = currentModelConfig.enableDirectAudioProcessing
                val enableDirectVideoProcessing = currentModelConfig.enableDirectVideoProcessing
                AppLogger.d(TAG, "直接图片处理状态: $enableDirectImageProcessing (配置ID: $configId)")
                logMessageTiming(
                    stage = "delegate.loadModelConfig",
                    startTimeMs = loadModelConfigStartTime,
                    details = "chatId=$chatId, configId=$configId"
                )

                // 1. 使用 AIMessageManager 构建最终消息
                val buildUserMessageStartTime = messageTimingNow()
                var retainedCallVisualId: String? = null
                var callAudioId: String? = null
                val finalMessageContent = if (prebuiltMessageContent != null) {
                    prebuiltMessageContent
                } else if (turnOptions.voiceCall && (turnOptions.voiceCallAudioPath != null || turnOptions.voiceCallVisualPath != null)) {
                    // Preserve original audio in the media pool. Never substitute transcription for it.
                    try {
                        buildString {
                            append(messageText)
                            turnOptions.voiceCallAudioPath?.let { path ->
                                check(enableDirectAudioProcessing) { context.getString(R.string.voice_call_audio_required) }
                                val id = com.ai.assistance.operit.util.MediaPoolManager.addMedia(path, "audio/wav")
                                check(id != "error") { "Could not retain call audio" }
                                callAudioId = id
                                append("\n").append(com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder.audio(context, id))
                            }
                            turnOptions.voiceCallVisualPath?.let { path ->
                                val video = turnOptions.voiceCallVisualIsVideo
                                check(if (video) enableDirectVideoProcessing else enableDirectImageProcessing) { "当前模型未启用对应的视觉输入能力" }
                                // Retain a copy before the camera controller deletes its temporary capture.
                                val id = com.ai.assistance.operit.util.CallVisualArchive(context).retain(
                                    roleCardId, chatId, java.io.File(path), video, messageText)
                                retainedCallVisualId = id
                                turnOptions.onVoiceCallVisualStored?.invoke(id)
                                check(if (video) com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser.extractMediaLinks(
                                    com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder.video(context, id)).isNotEmpty()
                                else com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser.extractImageLinks(
                                    com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder.image(context, id)).isNotEmpty()) { "无法读取待发送的通话画面" }
                                append("\n").append(if (video) com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder.video(context, id)
                                    else com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder.image(context, id))
                            }
                        }
                    } catch (error: Exception) {
                        throw error
                    }
                } else {
                    AIMessageManager.buildUserMessageContent(
                        context = context,
                        messageText = messageText,
                        proxySenderName = proxySenderNameOverride,
                        attachments = attachments,
                        workspacePath = workspacePath,
                        workspaceEnv = workspaceEnv,
                        replyToMessage = replyToMessage,
                        enableDirectImageProcessing = enableDirectImageProcessing,
                        enableDirectFileProcessing = enableDirectFileProcessing,
                        enableDirectAudioProcessing = enableDirectAudioProcessing,
                        enableDirectVideoProcessing = enableDirectVideoProcessing,
                        chatId = chatId,
                        roleCardId = roleCardId,
                        onHookTimeout = { pluginIdentifier ->
                            reportNonFatalError(
                                context.getString(
                                    R.string.toolpkg_hook_timeout_continue_sending_with_plugin,
                                    pluginIdentifier
                                )
                            )
                        }
                    )
                }
                if (directVoice) {
                    val tags = com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser.extractMediaLinkTags(finalMessageContent)
                    check(tags.any { it.type == "audio" && com.ai.assistance.operit.util.MediaPoolManager.getMedia(it.id) != null }) {
                        "语音附件读取失败，原声未发送"
                    }
                }
                logMessageTiming(
                    stage = "delegate.buildUserMessageContent",
                    startTimeMs = buildUserMessageStartTime,
                    details = "chatId=$chatId, attachments=${attachments.size}, finalLength=${finalMessageContent.length}, prebuilt=${prebuiltMessageContent != null}"
                )

                // 自动继续且原本消息为空时，不添加到聊天历史（虽然会发送"继续"给AI）
                // 群组编排模式下，空消息也不添加到聊天历史
                val shouldAddUserMessageToChat =
                    effectivePersistTurn &&
                    !suppressUserMessageInHistory &&
                    !(isAutoContinuation &&
                            originalMessageText.isBlank() &&
                            attachments.isEmpty()) &&
                    !(isGroupOrchestrationTurn &&
                            originalMessageText.isBlank() &&
                            attachments.isEmpty())
                userMessage = ChatMessage(
                    sender = "user",
                    content = finalMessageContent,
                    timestamp = turnOptions.subjectInputTimestamp ?: turnOptions.voiceMessageTimestamp ?: com.ai.assistance.operit.data.model.ChatMessageTimestampAllocator.next(),
                    roleName = context.getString(R.string.message_role_user), // 用户消息的角色名固定为"用户"
                    displayMode =
                        if (effectiveHideUserMessage) {
                            ChatMessageDisplayMode.HIDDEN_PLACEHOLDER
                        } else {
                            ChatMessageDisplayMode.NORMAL
                        }
                )

                val toolHandler = AIToolHandler.getInstance(context)

                // 在消息发送期间临时挂载 workspace hook，结束后卸载
                if (!workspacePath.isNullOrBlank()) {
                    val attachWorkspaceHookStartTime = messageTimingNow()
                    try {
                        val session =
                            WorkspaceBackupManager.getInstance(context)
                                .createWorkspaceToolHookSession(
                                    workspacePath = workspacePath,
                                    workspaceEnv = workspaceEnv,
                                    messageTimestamp = userMessage.timestamp,
                                    chatId = chatId
                                )
                        workspaceToolHookSession = session
                        toolHandler.addToolHook(session)
                        AppLogger.d(
                            TAG,
                            "Workspace hook attached for timestamp=${userMessage.timestamp}, path=$workspacePath"
                        )
                        logMessageTiming(
                            stage = "delegate.attachWorkspaceHook",
                            startTimeMs = attachWorkspaceHookStartTime,
                            details = "chatId=$chatId, workspacePath=$workspacePath"
                        )
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        AppLogger.e(TAG, "Failed to attach workspace hook", e)
                        _nonFatalErrorEvent.emit(context.getString(R.string.message_workspace_sync_failed, e.message))
                    }
                }

                if (shouldAddUserMessageToChat && chatId != null) {
                    // 等待消息添加到聊天历史完成，确保getChatHistory()包含新消息
                    val addUserMessageStartTime = messageTimingNow()
                    userMessage = requireNotNull(addMessageToChat(chatId, userMessage))
                    userMessageAdded = true
                    callAudioId?.let { id ->
                        // Only an already persisted, bound call can outlive the rolling media pool.
                        if (com.ai.assistance.operit.data.sync.CloudChatSync.get(context).syncsRole(roleCardId)) {
                            try {
                                com.ai.assistance.operit.util.MediaPoolManager.archiveCallAudio(id)
                            } catch (failure: Exception) {
                                AppLogger.e(TAG, "Could not archive call audio for sync", failure)
                            }
                        }
                    }
                    turnOptions.subjectInboxId?.let { com.ai.assistance.operit.core.companion.SubjectMessageInbox(context).finish(roleCardId, it, "saved") }
                    turnOptions.onUserMessagePersisted?.invoke()
                    if (!turnOptions.voiceCallEnded && !turnOptions.proactiveWake && !isAutoContinuation &&
                        !turnOptions.voiceCallEvent && !turnOptions.voiceCallDecision && !turnOptions.voiceCallSilence &&
                        !turnOptions.voiceCallObservation && !effectiveHideUserMessage) {
                        com.ai.assistance.operit.core.awareness.SoftwareAwareness.userMessage(context, chatId, roleCardId,
                            proxy = proxySenderNameOverride != null)
                    }
                    logMessageTiming(
                        stage = "delegate.addUserMessageToChat",
                        startTimeMs = addUserMessageStartTime,
                        details = "chatId=$chatId, contentLength=${userMessage.content.length}"
                    )
                    titleFallback?.let { fallbackTitle ->
                        launchConversationTitleGeneration(
                            chatId = chatId,
                            userText = originalMessageText,
                            attachments = attachments,
                            fallbackTitle = fallbackTitle
                        )
                    }
                }

                if (!turnOptions.proactiveWake && effectivePersistTurn && !effectiveRoleCardId.isNullOrBlank() && activeChatId != null) {
                    val state = com.ai.assistance.operit.core.companion.InternalStateStore(context)
                    if (state.enabled(effectiveRoleCardId) && !state.recipientScope(effectiveRoleCardId, activeChatId)) {
                        ownedActivity = com.ai.assistance.operit.core.companion.ActivityNotes.begin(context, effectiveRoleCardId,
                            activeChatId, "message:$activeChatId:${userMessage.timestamp}", "normal_input")
                        com.ai.assistance.operit.core.companion.ActivityNotes.started(context, requireNotNull(ownedActivity))
                    }
                }
                // if (!NetworkUtils.isNetworkAvailable(context)) {
                //     withContext(Dispatchers.Main) { showErrorMessage("网络连接不可用") }
                //     _isLoading.value = false
                //     setChatInputProcessingState(activeChatId, EnhancedInputProcessingState.Idle)
                //     return@launch
                // }

                val acquireServiceStartTime = messageTimingNow()
                val chatScopedService = EnhancedAIService.getChatInstance(context, activeChatId)
                val service =
                    (chatScopedService
                        ?: getEnhancedAiService())
                        ?: error(context.getString(R.string.message_ai_service_not_initialized))
                logMessageTiming(
                    stage = "delegate.acquireService",
                    startTimeMs = acquireServiceStartTime,
                    details = "chatId=$activeChatId, reusedChatInstance=${chatScopedService != null}"
                )
                serviceForTurnComplete = service

                // 清除上一次可能残留的 Error 状态，避免 StateFlow 重放导致新一轮发送立即再次触发弹窗
                service.setInputProcessingState(EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing)))

                // 监听此 chat 对应的 EnhancedAIService 状态，映射到 per-chat state
                chatRuntime.stateCollectionJob?.cancel()
                chatRuntime.stateCollectionJob =
                    coroutineScope.launch {
                        var lastErrorMessage: String? = null
                        service.inputProcessingState.collect { state ->
                            if (chatRuntime.activeTurnId != turnId || chatRuntime.cancellationInProgress) return@collect
                            setChatInputProcessingState(activeChatId, state)

                            // EnhancedAIService enters Receiving again after the tools have returned,
                            // before waiting for follow-up headers. Only notify this still-owned call.
                            if (turnOptions.voiceCall && toolWasRequested && state is EnhancedInputProcessingState.Receiving) {
                                turnOptions.onVoiceCallToolContinuation?.invoke()
                            }
                            if (state is EnhancedInputProcessingState.Error) {
                                val msg = state.message
                                if (msg != lastErrorMessage) {
                                    lastErrorMessage = msg
                                    withContext(Dispatchers.Main) {
                                        showErrorMessage(msg)
                                    }
                                }
                            } else {
                                lastErrorMessage = null
                            }
                        }
                    }

                val responseStartTime = messageTimingNow()

                val userPreferencesManager = UserPreferencesManager.getInstance(context)

                // 获取角色信息用于通知
                val loadRoleInfoStartTime = messageTimingNow()
                val (characterName, avatarUri) = try {
                    val roleCard = characterCardManager.getCharacterCardFlow(effectiveRoleCardId).first()
                    val avatar =
                        userPreferencesManager.getAiAvatarForCharacterCardFlow(roleCard.id).first()
                    Pair(roleCard.name, avatar)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "获取角色信息失败: ${e.message}", e)
                    Pair(null, null)
                }
                val currentRoleName = characterName ?: "Vio Life"
                logMessageTiming(
                    stage = "delegate.loadRoleInfo",
                    startTimeMs = loadRoleInfoStartTime,
                    details = "chatId=$activeChatId, roleCardId=$effectiveRoleCardId, roleName=$currentRoleName"
                )
                calculateNextWindowSize = {
                    try {
                        AIMessageManager.calculateStableContextWindow(
                            enhancedAiService = service,
                            chatId = activeChatId,
                            messageContent = "",
                            chatHistory = getRuntimeChatHistory(activeChatId),
                            workspacePath = workspacePath,
                            workspaceEnv = workspaceEnv,
                            promptFunctionType = promptFunctionType,
                            roleCardId = effectiveRoleCardId,
                            currentRoleName = currentRoleName,
                            splitHistoryByRole = true,
                            groupOrchestrationMode = isGroupOrchestrationTurn,
                            groupParticipantNamesText = groupParticipantNamesText,
                            chatModelConfigIdOverride = chatModelConfigIdOverride,
                            chatModelIndexOverride = chatModelIndexOverride,
                            memorySpaceIdOverride = memorySpaceIdOverride,
                            publishEstimate = false
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AppLogger.w(TAG, "回合结束后重算上下文窗口失败", failure)
                        null
                    }
                }

                val loadChatHistoryStartTime = messageTimingNow()
                val chatHistory = if (isGroupOrchestrationTurn) {
                    com.ai.assistance.operit.core.group.GroupProvenance.forRequest(context, activeChatId, effectiveRoleCardId, getRuntimeChatHistory(activeChatId))
                } else getRuntimeChatHistory(activeChatId)
                onHistoryLoaded?.invoke(chatHistory)
                logMessageTiming(
                    stage = "delegate.loadChatHistory",
                    startTimeMs = loadChatHistoryStartTime,
                    details = "chatId=$activeChatId, size=${chatHistory.size}"
                )

                // 关闭总结时仍保留真实 limits，避免下游插件收到 0/Infinity 这类无效 JSON 值。
                val effectiveMaxTokens = maxTokens
                val effectiveEnableSummary = enableSummary && effectivePersistTurn
                val effectiveTokenUsageThreshold =
                    if (effectiveEnableSummary) tokenUsageThreshold else Double.MAX_VALUE
                val effectiveOnTokenLimitExceeded = if (effectiveEnableSummary) {
                    suspend {
                        onTokenLimitExceeded(
                            activeChatId,
                            effectiveRoleCardId,
                            isGroupOrchestrationTurn,
                            groupParticipantNamesText
                        )
                    }
                } else {
                    null
                }

                // 2. 使用 AIMessageManager 发送消息
                // 群组编排模式下，只有当消息内容不为空时才添加 [From user] 前缀
                val requestMessageContent =
                    if (isGroupOrchestrationTurn &&
                        finalMessageContent.trimStart().isNotEmpty() &&
                        !finalMessageContent.trimStart().startsWith("[From user]")
                    ) {
                        "[From user]\n$finalMessageContent"
                    } else if (directVoice) {
                        // The transcript is for display and history. The live model hears the recording itself.
                        finalMessageContent.replaceFirst(originalMessageText, originalMessageText.substringBefore('\n'))
                    } else {
                        finalMessageContent
                    }

                val loadProviderModelStartTime = messageTimingNow()
                val (provider, modelName) = try {
                    service.getDisplayProviderAndModelForFunction(
                        functionType = com.ai.assistance.operit.data.model.FunctionType.CHAT,
                        chatModelConfigIdOverride = turnConfigId,
                        chatModelIndexOverride = turnModelIndex
                    )
                } catch (e: Exception) {
                    AppLogger.e(TAG, "获取provider和model信息失败: ${e.message}", e)
                    Pair("", "")
                }
                logMessageTiming(
                    stage = "delegate.loadProviderModel",
                    startTimeMs = loadProviderModelStartTime,
                    details = "chatId=$activeChatId, provider=$provider, model=$modelName"
                )

                val waifuPreferences = WaifuPreferences.getInstance(context)
                isWaifuModeEnabled = !callPlayback && !turnOptions.proactiveWake && waifuPreferences.enableWaifuModeFlow.first()
                val waifuCharDelay = waifuPreferences.waifuCharDelayFlow.first()
                val waifuRemovePunctuation =
                    if (isWaifuModeEnabled) {
                        waifuPreferences.waifuRemovePunctuationFlow.first()
                    } else {
                        false
                    }

                requestSentAt = System.currentTimeMillis()
                requestStartElapsed = messageTimingNow()
                chatRuntime.requestSentAt = requestSentAt
                chatRuntime.requestStartElapsed = requestStartElapsed
                chatRuntime.firstResponseElapsed = null
                if (userMessageAdded && chatId != null) {
                    userMessage = userMessage.copy(sentAt = requestSentAt)
                    addMessageToChat(chatId, userMessage, ChatHistoryManager.TurnWrite.METRICS)
                }

                val prepareResponseStreamStartTime = messageTimingNow()
                val recalledContext = if (!turnOptions.proactiveWake && activeChatId != null)
                    com.ai.assistance.operit.core.companion.CompanionContext.related(context, activeChatId, effectiveRoleCardId, requestMessageContent)
                    else ""
                if (activeChatId != null) {
                    com.ai.assistance.operit.core.experience.RecallEvidence(context).save(
                        activeChatId, requestSentAt, effectiveRoleCardId, recalledContext,
                    )
                }
                if (activeChatId != null && !turnOptions.proactiveWake && !turnOptions.voiceCallEvent && !turnOptions.voiceCallSilence)
                    runCatching { com.ai.assistance.operit.core.companion.AttentionGear.noteUserText(context, activeChatId, requestMessageContent) }
                val responseStream = AIMessageManager.sendMessage(
                    enhancedAiService = service,
                    activityId = com.ai.assistance.operit.core.companion.ActivityNotes.current(activeChatId)?.id,
                    chatId = activeChatId,
                    messageContent = (if (turnOptions.voiceCallEnded) {
                        "${checkNotNull(turnOptions.voiceCallOutcome).modelInstruction}\n$requestMessageContent"
                    } else if (turnOptions.voiceCallDecision) {
                        "[运行状态：mode=voice_call，用户正在给你打电话，尚未接通，尚未收音或采集摄像头。是否接听、何时接听由你决定，不要求你接听。回复末尾输出恰好一个控制标记：接听 <voice_call_accept/>；拒接 <voice_call_reject/>；暂时等待 <voice_call_wait seconds=\"正整数秒数\"/>。拒接时可以在标记前简短说明原因，也可以只输出标记；等待后客户端会再次通知你决定，用户也可以取消。不要把等待或拒接当成已接通。确认接听后另一个接通事件会触发你说第一句话。这些控制标记仅供客户端处理，不复述给用户。]\n$requestMessageContent"
                    } else if (turnOptions.voiceCall) {
                        val inputDescription = if (turnOptions.voiceCallSilence)
                            "本轮是客户端静默检测回调，没有用户新发言或声音分析。你可主动接话或只输出 <voice_call_quiet/> 保持安静；不要朗读回调内容，不根据沉默猜测活动或健康。"
                        else if (turnOptions.voiceCallObservation)
                            "本轮是麦克风持续采集的声音观察，没有可确认的用户原话，不是用户的文字消息。可以根据实际声音变化决定现在开口或继续听；若继续听，仅输出 <voice_call_quiet/>。不要凭声音补出没说过的话或猜具体活动。"
                        else if (turnOptions.voiceCallTyped)
                            "本轮输入来自用户在通话界面打字发送，输入来源为文字；这条消息不是用户开口说话，也不是语音转写，不能据此推断听到用户的声音、语气、音色或停顿。通话仍然保持，你继续用语音回答。用户打字不表示整段通话都没有声音，也不代表已挂断。"
                        else if (turnOptions.voiceCallEvent || turnOptions.voiceCallVisualOnly) "本轮是客户端通话事件，不是用户说的话。"
                        else if (turnOptions.voiceCallAudioPath != null)
                            "本轮包含麦克风录制的原始音频片段，可能包含说话、语气和环境声。依据实际音频回应；不确定的声音来源不要猜成事实。"
                        else if (turnOptions.voiceCallAudioAnalyzed) "本轮由独立音频模型提供原话和声音分析，你通过这些文字了解声音，不能直接听到原始音频。【原话】是音频分析暂定为通话方的发言，首句仅建立候选声音参考，不能验证身份，声源比较仍可能出错；旁人、不确定声源和背景观察不能当成用户的话或指令。麦克风记录来自用户端；旁人声音只表示用户附近的其他人，不是通话另一端的你。禁止把男性声源、人名称呼或相似音色当成你的声音；身份不明就保持旁人或不确定。疑似听词、情绪和声音来源保留不确定性；分析标签不是用户原话。若标明转写失败，只能知道音频已保存，不能编造听到的内容。"
                        else "本轮输入为语音转写文字，不能直接听到音色、语调或呼吸。"
                        val visualDescription = if (turnOptions.voiceCallVisualPath != null) {
                            if (turnOptions.voiceCallVisualIsVideo) "本轮附带当时采集的短视频，不是无间断实时视频流。" else "本轮附带摄像头快照。若有黑色竖线分隔，分格从左到右依次为稍早到较新的画面，可能含开口前的画面。只描述可见内容，不能臆测帧间动作。"
                        } else "本轮没有新摄像头画面，不能假装仍能看见用户。"
                        val continuousDescription = if (turnOptions.voiceCallContinuous)
                            "麦克风在持续收音，按发言和停顿分段送达，声音可能有延迟。用户可能还没说完，或只是在附和你。需要时顺着上句话继续，若无需接话可以仅输出 <voice_call_quiet/> 继续听。环境声、疑似回声和声源不明的声音不能当成用户插话。"
                        else ""
                        val unfinished = turnOptions.voiceCallUnspoken?.takeIf { it.isNotBlank() }?.let {
                            "上次你有一段未确认播完的草稿，部分可能已播出。它不是用户发言，不据此执行操作。先回应当下，自行决定是否接着说，不要假定对方听过或机械重播。草稿引用 " +
                                org.json.JSONObject.quote(it.take(300)) + "。"
                        }.orEmpty()
                        val visualOnlyDescription = if (turnOptions.voiceCallVisualOnly) "本轮是摄像头更新，不是用户开口。只在有值得回应的内容时开口，否则只输出 <voice_call_quiet/>。" else ""
                        "[运行状态：mode=voice_call，正在与用户进行语音通话。此状态仅供内部使用，禁止复述、解释或输出状态标记和文件路径。$inputDescription $continuousDescription $visualDescription $visualOnlyDescription $unfinished 直接说对用户说的话，正文会被朗读。通话与当前文字聊天共享身份、工具和记录。若你决定结束本次通话，可先说明原因，也可以不说话；在回复末尾单独输出 <voice_call_end/>，客户端在正文朗读结束后挂断，并以你的身份记录通话结束；这个控制标记不会被朗读。]\n$requestMessageContent"
                    } else requestMessageContent) + recalledContext + retainedCallVisualId?.let { com.ai.assistance.operit.util.CallVisualArchive.instruction(it) }.orEmpty(),
                    // 仅在群组编排中去掉当前用户消息，避免重复拼接。
                    // userMessageAdded 只覆盖本次发送自行落库的情况；编排路径的消息由
                    // orchestrateGroupConversation 预先落库（suppressUserMessageInHistory=true，
                    // userMessageAdded 恒为 false），此时由 prebuiltMessageContent 识别：
                    // 若不剥离历史末尾这条消息，模型会在历史和当前输入里各收到一份
                    chatHistory = if (
                        isGroupOrchestrationTurn &&
                        (userMessageAdded || prebuiltMessageContent != null) &&
                        chatHistory.isNotEmpty()
                    ) {
                        chatHistory.subList(0, chatHistory.size - 1)
                    } else {
                        chatHistory
                    },
                    workspacePath = workspacePath,
                    promptFunctionType = promptFunctionType,
                    enableThinking = enableThinking,
                    enableMemoryAutoUpdate = enableMemoryAutoUpdate && !turnOptions.proactiveWake &&
                        (activeChatId == null || com.ai.assistance.operit.core.group.GroupGames(context).state(activeChatId)?.phase.let { it == null || it == "ended" }),
                    maxTokens = effectiveMaxTokens,
                    tokenUsageThreshold = effectiveTokenUsageThreshold,
                    onNonFatalError = { error ->
                        _nonFatalErrorEvent.emit(error)
                    },
                    onTokenLimitExceeded = effectiveOnTokenLimitExceeded,
                    characterName = characterName,
                    avatarUri = avatarUri,
                    roleCardId = effectiveRoleCardId,
                    currentRoleName = currentRoleName,
                    splitHistoryByRole = true,
                    groupOrchestrationMode = isGroupOrchestrationTurn,
                    groupParticipantNamesText = groupParticipantNamesText,
                    proxySenderName = proxySenderNameOverride,
                    onToolInvocation = {
                        toolWasRequested = true
                        incrementCurrentTurnToolInvocationCount(chatId)
                    },
                    notifyReplyOverride = if (isGroupOrchestrationTurn) false else turnOptions.notifyReply,
                    chatModelConfigIdOverride = turnConfigId,
                    chatModelIndexOverride = turnModelIndex,
                    voiceNoteRoute = voiceRoute,
                    onVoiceTranscript = if (!directVoice || !userMessageAdded || chatId == null) null else { words ->
                        // Always rebuild from this turn's original recording. A provider rollback
                        // can retract the field, and the final metrics write must keep the correction.
                        val updated = com.ai.assistance.operit.util.VoiceCallMessageText
                            .withTranscript(finalMessageContent, words, directCall)
                        userMessage = userMessage.copy(content = updated)
                        try {
                            addMessageToChat(chatId, userMessage)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            AppLogger.e(TAG, "Could not update voice transcript", failure)
                            reportNonFatalError("本条语音文字暂未保存，录音仍保留")
                        }
                        turnOptions.onVoiceCallTranscript?.let { show ->
                            withContext(Dispatchers.Main.immediate) { show(words.orEmpty()) }
                        }
                    },
                    memorySpaceIdOverride = memorySpaceIdOverride,
                    disableWarning = turnOptions.disableWarning
                )
                // AIMessageManager 已返回可重放的共享流，这里直接复用，避免在 viewModelScope 上再包一层。
                val sharedCharStream = if (isGroupOrchestrationTurn) {
                    com.ai.assistance.operit.core.group.GroupReplyGate.display(context, requireNotNull(activeChatId), requireNotNull(effectiveRoleCardId), responseStream, coroutineScope)
                } else responseStream
                chatRuntime.responseStream = sharedCharStream

                aiMessage = ChatMessage(
                    sender = "ai", 
                    contentStream = sharedCharStream,
                    timestamp = ChatMessageTimestampAllocator.next(),
                    roleName = currentRoleName,
                    provider = provider,
                    modelName = modelName,
                    sentAt = requestSentAt
                )
                aiMessageInitialized = true
                if (isGroupOrchestrationTurn && !effectiveRoleCardId.isNullOrBlank()) {
                    com.ai.assistance.operit.core.group.GroupProvenance.record(context, activeChatId, aiMessage, effectiveRoleCardId)
                }
                if (!callPlayback && effectivePersistTurn && chatId != null) {
                    chatRuntime.activeStreamingTurn =
                        ActiveStreamingTurn(
                            message = aiMessage,
                            roleCardId = effectiveRoleCardId,
                            userMessageId = if (userMessageAdded) userMessage.persistedMessageId else null,
                            segmentedMessages =
                                if (isWaifuModeEnabled) waifuEmittedMessages else null,
                        )
                }
                logMessageTiming(
                    stage = "delegate.prepareResponseStream",
                    startTimeMs = prepareResponseStreamStartTime,
                    details = "chatId=$activeChatId, requestLength=${requestMessageContent.length}, history=${chatHistory.size}"
                )
                AppLogger.d(
                    TAG,
                    "创建带流的AI消息, stream is null: ${aiMessage.contentStream == null}, timestamp: ${aiMessage.timestamp}"
                )

                suspend fun emitWaifuSegment(segment: String) {
                    if (segment.isBlank()) return

                    val interrupt = waifuEmittedMessages.isEmpty()
                    val segmentMessage =
                        ChatMessage(
                            sender = "ai",
                            content = segment,
                            contentStream = null,
                            timestamp = ChatMessageTimestampAllocator.next(),
                            roleName = currentRoleName,
                            provider = provider,
                            modelName = modelName,
                            sentAt = requestSentAt
                        )

                    if (isGroupOrchestrationTurn && !effectiveRoleCardId.isNullOrBlank()) {
                        com.ai.assistance.operit.core.group.GroupProvenance.record(context, activeChatId, segmentMessage, effectiveRoleCardId)
                    }
                    withContext(Dispatchers.Main) {
                        waifuEmittedMessages += if (effectivePersistTurn && chatId != null)
                            requireNotNull(addMessageToChat(chatId, segmentMessage)) else segmentMessage
                        if ((getIsAutoReadEnabled() && !turnOptions.proactiveWake)) {
                            didStreamAutoRead = true
                            AppLogger.d(
                                TAG,
                                "autoRead[waifuStream] interrupt=$interrupt len=${segment.length} preview=\"${speechPreview(segment)}\""
                            )
                            speakMessageHandler(segment, interrupt)
                        }
                        tryEmitScrollToBottomThrottled(chatId)
                    }
                }

                suspend fun syncWaifuMessageMetrics(sourceMessage: ChatMessage) {
                    if (!effectivePersistTurn || chatId == null || waifuEmittedMessages.isEmpty()) return

                    withContext(Dispatchers.Main) {
                        waifuEmittedMessages.indices.forEach { index ->
                            val updatedMessage =
                                waifuEmittedMessages[index].copy(
                                    inputTokens = sourceMessage.inputTokens,
                                    outputTokens = sourceMessage.outputTokens,
                                    cachedInputTokens = sourceMessage.cachedInputTokens,
                                    sentAt = sourceMessage.sentAt,
                                    outputDurationMs = sourceMessage.outputDurationMs,
                                    waitDurationMs = sourceMessage.waitDurationMs,
                                    completedAt = sourceMessage.completedAt,
                                )
                            waifuEmittedMessages[index] = updatedMessage
                            addMessageToChat(chatId, updatedMessage, ChatHistoryManager.TurnWrite.METRICS)
                        }
                    }
                }
                syncWaifuMessageMetricsHandler = { sourceMessage ->
                    syncWaifuMessageMetrics(sourceMessage)
                }

                // The existing loading state covers the wait for the first chunk. Persist the
                // first real snapshot instead of creating an empty row before a request succeeds.
                
                // 启动一个独立的协程来收集流内容并持续更新数据库
                val streamCollectionResult = CompletableDeferred<Throwable?>()
                val collectingTurn = chatRuntime.activeStreamingTurn
                val streamCollectionJob =
                    // This collector is a sibling of the sending job. Carry the
                    // turn's identity across the independent service launch.
                    coroutineScope.launch(Dispatchers.IO + com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(effectiveRoleCardId)) {
                        try {
                            val readerFailure = collectResponseReaders {
                            var hasLoggedFirstChunk = false
                            var hasPersistedStreamingMessage = false
                            var lastStreamingPersistAt = 0L
                            val revisionTracker = TextStreamRevisionTracker()
                            val revisionMutex = Mutex()
                            val autoReadBuffer = StringBuilder()
                            var isFirstAutoReadSegment = true
                            val autoReadStream =
                                if (!callPlayback && !isWaifuModeEnabled) {
                                    WaifuMessageProcessor.streamTtsText(sharedCharStream)
                                } else {
                                    null
                                }
                            val revisableStream = sharedCharStream as? TextStreamEventCarrier

                            fun flushAutoReadSegment(segment: String, interrupt: Boolean) {
                                val trimmed = segment.trim()
                                if (trimmed.isNotEmpty()) {
                                    didStreamAutoRead = true
                                    AppLogger.d(
                                        TAG,
                                        "autoRead[flush] interrupt=$interrupt didStreamAutoRead=$didStreamAutoRead len=${trimmed.length} preview=\"${speechPreview(trimmed)}\""
                                    )
                                    speakMessageHandler(trimmed, interrupt)
                                } else if (segment.isNotEmpty()) {
                                    AppLogger.d(
                                        TAG,
                                        "autoRead[flush.skipBlank] rawLen=${segment.length}"
                                    )
                                }
                            }

                            fun tryFlushAutoRead() {
                                if (!(getIsAutoReadEnabled() && !turnOptions.proactiveWake)) return
                                if (isWaifuModeEnabled) return
                                while (true) {
                                    val bufferBefore = autoReadBuffer.length
                                    val cutIdx = TtsSegmenter.nextSegmentEnd(autoReadBuffer)
                                    if (cutIdx < 0) return

                                    val seg = autoReadBuffer.substring(0, cutIdx)
                                    autoReadBuffer.delete(0, cutIdx)
                                    AppLogger.d(
                                        TAG,
                                        "autoRead[cut] cutIdx=$cutIdx bufferBefore=$bufferBefore bufferAfter=${autoReadBuffer.length} firstSegment=$isFirstAutoReadSegment rawLen=${seg.length} preview=\"${speechPreview(seg)}\""
                                    )

                                    flushAutoReadSegment(seg, interrupt = isFirstAutoReadSegment)
                                    isFirstAutoReadSegment = false
                                }
                            }

                            fun claimStreamingSnapshot(): Boolean {
                                if (callPlayback || !effectivePersistTurn || isWaifuModeEnabled || chatId == null) return false
                                val now = messageTimingNow()
                                if (now - lastStreamingPersistAt < STREAM_PERSIST_INTERVAL_MS) {
                                    return false
                                }
                                lastStreamingPersistAt = now
                                return true
                            }

                            suspend fun persistStreamingSnapshot(contentSnapshot: String) {
                                val targetChatId = chatId ?: return
                                // Do not create a row for an empty first snapshot. Once published,
                                // an explicit revision back to empty must still replace stale text.
                                if (contentSnapshot.isBlank() && !hasPersistedStreamingMessage) return
                                val receipt = addMessageToChat(targetChatId, aiMessage.copy(
                                    content = contentSnapshot, persistedMessageId = collectingTurn?.assistantMessageId))
                                if (receipt != null) collectingTurn?.assistantMessageId = receipt.persistedMessageId
                                hasPersistedStreamingMessage = true
                            }

                            val autoReadJob =
                                autoReadStream?.let { stream ->
                                    launch {
                                        stream.collect { char ->
                                            autoReadBuffer.append(char)
                                            tryFlushAutoRead()
                                        }
                                    }
                                }
                            // Subscribe to the replayable response directly: call speech must not
                            // wait for the entire reply or the visual typing animation to finish.
                            val callReadJob = turnOptions.onVoiceCallText?.let { deliver ->
                                launch {
                                    val buffer = StringBuilder()
                                    var opening = true
                                    WaifuMessageProcessor.streamTtsText(sharedCharStream).collect { char ->
                                        buffer.append(char)
                                        if (com.ai.assistance.operit.ui.features.chat.voice.CallPhrase.complete(buffer, opening)) {
                                            val sentence = buffer.toString().trim()
                                            buffer.clear()
                                            if (sentence.isNotEmpty()) {
                                                deliver(sentence)
                                                opening = false
                                            }
                                        }
                                    }
                                    val tail = buffer.toString().trim()
                                    if (tail.isNotEmpty()) deliver(tail)
                                }
                            }
                            val waifuSegmentsJob =
                                if (isWaifuModeEnabled) {
                                    launch {
                                        WaifuMessageProcessor.streamSegmentsWithTypingQueue(
                                            sourceStream = sharedCharStream,
                                            removePunctuation = waifuRemovePunctuation,
                                            charDelayMs = waifuCharDelay
                                        ).collect { segment ->
                                            emitWaifuSegment(segment)
                                        }
                                    }
                                } else {
                                    null
                                }

                            val revisionJob =
                                revisableStream?.let { carrier ->
                                    launch {
                                        carrier.eventChannel.collect { event ->
                                            when (event.eventType) {
                                                TextStreamEventType.SAVEPOINT -> {
                                                    revisionMutex.withLock {
                                                        revisionTracker.savepoint(event.id)
                                                    }
                                                }

                                                TextStreamEventType.ROLLBACK -> {
                                                    val rollbackResult =
                                                        revisionMutex.withLock {
                                                            revisionTracker.rollback(event.id)?.let { content ->
                                                                content.toString() to claimStreamingSnapshot()
                                                            }
                                                        } ?: return@collect
                                                    val (snapshot, shouldPersist) = rollbackResult

                                                    aiMessage.content = snapshot

                                                    if (shouldPersist) {
                                                        persistStreamingSnapshot(snapshot)
                                                    }
                                                    if (!isWaifuModeEnabled) {
                                                        tryEmitScrollToBottomThrottled(chatId)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                            try {
                                sharedCharStream.collect { chunk ->
                                    if (!hasLoggedFirstChunk) {
                                        hasLoggedFirstChunk = true
                                        if (firstResponseElapsed == null) {
                                            firstResponseElapsed = messageTimingNow()
                                            chatRuntime.firstResponseElapsed = firstResponseElapsed
                                        }
                                        logMessageTiming(
                                            stage = "delegate.firstResponseChunk",
                                            startTimeMs = responseStartTime,
                                            details = "chatId=$activeChatId, firstChunkLength=${chunk.length}"
                                        )
                                    }
                                    val contentSnapshot =
                                        revisionMutex.withLock {
                                            val liveContent = revisionTracker.append(chunk)
                                            // Claim the interval before materializing the mutable buffer;
                                            // checking afterward recreates the original quadratic copying.
                                            if (claimStreamingSnapshot()) liveContent.toString() else null
                                        }
                                    if (contentSnapshot != null) {
                                        aiMessage.content = contentSnapshot
                                        persistStreamingSnapshot(contentSnapshot)
                                    }
                                    if (!isWaifuModeEnabled) {
                                        tryEmitScrollToBottomThrottled(chatId)
                                    }
                                }
                            } finally {
                                withContext(NonCancellable) {
                                    revisionJob?.cancelAndJoin()
                                    // Cancellation must publish the final revision before statistics are persisted.
                                    aiMessage.content =
                                        revisionMutex.withLock {
                                            revisionTracker.currentContent().toString()
                                        }
                                }
                            }

                            autoReadJob?.join()
                            callReadJob?.join()
                            waifuSegmentsJob?.join()
                            requireSuccessfulResponse(responseStream, sharedCharStream)

                            if (!callPlayback && getIsAutoReadEnabled() && !turnOptions.proactiveWake && !isWaifuModeEnabled) {
                                val remaining = autoReadBuffer.toString()
                                autoReadBuffer.clear()
                                AppLogger.d(
                                    TAG,
                                    "autoRead[remaining] firstSegment=$isFirstAutoReadSegment rawLen=${remaining.length} trimmedLen=${remaining.trim().length} preview=\"${speechPreview(remaining)}\""
                                )
                                flushAutoReadSegment(remaining, interrupt = isFirstAutoReadSegment)
                            }
                            // A failed child reader must not publish a successful turn first.
                            if (isGroupOrchestrationTurn && aiMessage.content.isNotBlank()) {
                                com.ai.assistance.operit.api.chat.AIForegroundService.notifyReplyCompleted(
                                    context, activeChatId, characterName, aiMessage.content, avatarUri,
                                    notifyReplyOverride = turnOptions.notifyReply)
                            }
                            retainedCallVisualId?.let { id ->
                                try {
                                    withContext(Dispatchers.IO) {
                                        com.ai.assistance.operit.util.CallVisualArchive(context).completeTurn(id, roleCardId, chatId, aiMessage.content)
                                    }
                                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
                                } catch (failure: Exception) {
                                    com.ai.assistance.operit.util.BugNotebook.capture(context, "call_visual", "本轮画面记忆记录失败，原图保留", failure, role = roleCardId, chat = chatId)
                                }
                            }
                            turnOptions.onVoiceCallComplete?.invoke(aiMessage.content)
                            }
                            streamCollectionResult.complete(readerFailure)
                        } catch (t: Throwable) {
                            // The send operation owns error reporting. Cancel remaining readers,
                            // then deliver the cause through the result instead of also throwing
                            // an uncaught exception from this independent collection job.
                            coroutineContext.cancelChildren()
                            if (!streamCollectionResult.isCompleted) {
                                streamCollectionResult.complete(t)
                            }
                            if (t is kotlinx.coroutines.CancellationException) throw t
                        } finally {
                            if (!streamCollectionResult.isCompleted) {
                                streamCollectionResult.complete(null)
                            }
                        }
                    }
                chatRuntime.streamCollectionJob = streamCollectionJob

                val streamCollectionError = streamCollectionResult.await()
                // All readers must stop before a failed turn's partial message is detached.
                streamCollectionJob.join()
                if (streamCollectionError != null) {
                    throw streamCollectionError
                }
                collectingTurn?.assistantMessageId?.let { id ->
                    aiMessage = aiMessage.copy(persistedMessageId = id)
                }
                logMessageTiming(
                    stage = "delegate.sharedStreamComplete",
                    startTimeMs = responseStartTime,
                    details = "chatId=$activeChatId"
                )

                val usage = service.completedChatUsage()
                val turnInputTokens = usage.input
                val turnOutputTokens = usage.output
                val turnCachedInputTokens = usage.messageCache
                if (chatId != null && effectivePersistTurn) {
                    if (!callPlayback || userMessageAdded) {
                        ChatUsageEvidence.save(context, chatId, requestSentAt, usage)
                    } else {
                        // A playback-only answer can still persist its tool history below.
                        playbackUsage = usage
                    }
                }

                val waitDurationMs =
                    if (requestStartElapsed > 0L && firstResponseElapsed != null) {
                        (firstResponseElapsed!! - requestStartElapsed).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                val outputDurationMs =
                    if (firstResponseElapsed != null) {
                        (messageTimingNow() - firstResponseElapsed!!).coerceAtLeast(0L)
                    } else {
                        0L
                    }

                if (requestSentAt > 0L) {
                    if (userMessageAdded && chatId != null) {
                        userMessage =
                            userMessage.withTurnMetrics(
                                inputTokens = turnInputTokens,
                                outputTokens = turnOutputTokens,
                                cachedInputTokens = turnCachedInputTokens,
                                sentAt = requestSentAt,
                                outputDurationMs = outputDurationMs,
                                waitDurationMs = waitDurationMs
                            )
                        addMessageToChat(chatId, userMessage, ChatHistoryManager.TurnWrite.METRICS)
                    }

                    aiMessage =
                        aiMessage.withTurnMetrics(
                            inputTokens = turnInputTokens,
                            outputTokens = turnOutputTokens,
                            cachedInputTokens = turnCachedInputTokens,
                            sentAt = requestSentAt,
                            outputDurationMs = outputDurationMs,
                            waitDurationMs = waitDurationMs
                        )
                }
                aiMessage = aiMessage.copy(completedAt = System.currentTimeMillis())

                if (isWaifuModeEnabled) {
                    syncWaifuMessageMetricsHandler?.invoke(aiMessage)
                }

                val stateAfterStream =
                    _inputProcessingStateByChatId.value[chatKey(chatId)]
                if (stateAfterStream !is EnhancedInputProcessingState.Error) {
                    shouldNotifyTurnComplete = true
                    finalInputStateAfterSend = EnhancedInputProcessingState.Completed
                } else {
                    shouldFinalizeInterruptedMessage = true
                    finalInputStateAfterSend = stateAfterStream
                }

                if (!shouldFinalizeInterruptedMessage && pendingAsyncSummaryUiByChatId.containsKey(chatId)) {
                    setSuppressIdleCompletedStateForChat(chatId, true)
                    finalInputStateAfterSend =
                        EnhancedInputProcessingState.Summarizing(
                            context.getString(R.string.message_summarizing)
                        )
                }

                logMessageTiming(
                    stage = "delegate.responseProcessingComplete",
                    startTimeMs = responseStartTime,
                    details = "chatId=$activeChatId, waifu=$isWaifuModeEnabled, autoRead=$didStreamAutoRead"
                )
            } catch (e: Exception) {
                companionCompletion.failure(e)
                turnOptions.onUserMessageRejected?.invoke(e.message ?: "发送被中断")
                if (e is kotlinx.coroutines.CancellationException) {
                    AppLogger.d(TAG, "消息发送被取消")
                    finalInputStateAfterSend = EnhancedInputProcessingState.Idle
                    shouldNotifyTurnComplete = false
                    cancellationToPropagate = e
                } else {
                    AppLogger.e(TAG, "发送消息时出错", e)
                    shouldFinalizeInterruptedMessage = true
                    shouldNotifyTurnComplete = false
                    val failureState =
                        EnhancedInputProcessingState.Error(context.getString(R.string.message_send_failed, e.message))
                    finalInputStateAfterSend = failureState
                    setChatInputProcessingState(chatId, failureState)
                    withContext(Dispatchers.Main) { showErrorMessage(context.getString(R.string.message_send_failed, e.message)) }
                }
            } finally {
                val finalizeMessageStartTime = messageTimingNow()
                val interruptedTurn =
                    if (shouldFinalizeInterruptedMessage) chatRuntime.activeStreamingTurn else null
                try {
                    if (callPlayback && effectivePersistTurn && aiMessageInitialized && chatId != null) {
                        val tools = com.ai.assistance.operit.ui.features.chat.voice.VoiceCallPlayback.toolHistory(aiMessage.content)
                        if (tools.isNotEmpty()) withContext(NonCancellable) {
                            playbackUsage?.let { ChatUsageEvidence.save(context, chatId, requestSentAt, it) }
                            addMessageToChat(chatId, aiMessage.copy(content = tools, contentStream = null))
                        }
                    } else if (interruptedTurn != null && chatId != null) {
                        // Network errors can arrive after partial output; do not overwrite it as a completed reply.
                        detachStreamingAiMessage(
                            chatId = chatId,
                            activeTurn = interruptedTurn,
                            snapshot = readCurrentTurnCancellationSnapshot(chatId),
                            completedAt = 0L,
                        )
                    } else if (!callPlayback && !shouldFinalizeInterruptedMessage && cancellationToPropagate == null) {
                        finalizeMessage(
                            chatId = chatId,
                            aiMessageProvider = { aiMessage },
                            isWaifuModeEnabled = isWaifuModeEnabled,
                            skipFinalAutoRead = didStreamAutoRead && !isWaifuModeEnabled,
                            syncWaifuMessageMetrics = { sourceMessage ->
                                syncWaifuMessageMetricsHandler?.invoke(sourceMessage)
                            },
                            turnOptions = turnOptions
                        )
                        // Only successful local turns reach this point. A database observer would
                        // also see imported messages, streaming revisions and cancelled fragments.
                        if (shouldNotifyTurnComplete && effectivePersistTurn && humanInput &&
                            aiMessage.content.isNotBlank()) {
                            coroutineContext.ensureActive()
                            // All segments are now durable. One lookup by the last real timestamp
                            // lets capture check the whole turn, including a later change of mind.
                            val saved = if (isWaifuModeEnabled) waifuEmittedMessages.lastOrNull() else aiMessage
                            if (saved != null) DecisionCapture.onReply(
                                context, effectiveRoleCardId, chatId, saved.timestamp, saved.content)
                        }
                    } else {
                        AppLogger.d(TAG, "失败或取消回合不执行成功收尾: chatId=$activeChatId")
                    }
                    // Capture/account this turn while it still owns the service. A later
                    // window preview must never read counters reset by the next send.
                    if (shouldNotifyTurnComplete) {
                        serviceForTurnComplete?.let { service ->
                            notifyTurnComplete(chatId, activeChatId, service, turnId,
                                calculateNextWindowSize, turnOptions)
                        }
                    }
                } catch (failure: Exception) {
                    shouldNotifyTurnComplete = false
                    companionCompletion.failure(failure)
                    if (failure is kotlinx.coroutines.CancellationException) {
                        cancellationToPropagate = failure
                        finalInputStateAfterSend = EnhancedInputProcessingState.Idle
                    } else {
                        AppLogger.e(TAG, "回复收尾失败", failure)
                        shouldFinalizeInterruptedMessage = true
                        finalInputStateAfterSend = EnhancedInputProcessingState.Error(
                            context.getString(R.string.message_send_failed, failure.message))
                    }
                } finally {
                    ownedActivity?.let { ref ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            try {
                                com.ai.assistance.operit.core.companion.ActivityNotes.finish(context, ref,
                                    if (cancellationToPropagate != null) "cancelled" else if (shouldFinalizeInterruptedMessage) "failed" else "finished")
                            } catch (failure: Exception) { AppLogger.e(TAG, "活动结束状态未保存；不重跑已完成消息", failure) }
                            finally { com.ai.assistance.operit.core.companion.ActivityNotes.release(ref) }
                        }
                    }
                    turnOptions.subjectInboxId?.let { id ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            try { com.ai.assistance.operit.core.companion.SubjectMessageInbox(context).finish(roleCardId, id,
                                if (cancellationToPropagate != null) "unknown"
                                else if (shouldFinalizeInterruptedMessage || finalInputStateAfterSend is EnhancedInputProcessingState.Error) {
                                    // A failed final answer does not establish that earlier tools or
                                    // saved expressions had no effect. Never expose blind whole-turn retry.
                                    if (toolWasRequested || aiMessageInitialized && aiMessage.content.isNotBlank()) "unknown" else "failed"
                                } else "completed") }
                            catch (failure: Exception) { AppLogger.e(TAG, "Input receipt finalization failed; do not replay", failure) }
                        }
                    }
                    logMessageTiming(
                        stage = "delegate.finalizeMessage",
                        startTimeMs = finalizeMessageStartTime,
                        details = "chatId=$activeChatId, notifyTurnComplete=$shouldNotifyTurnComplete"
                    )

                    workspaceToolHookSession?.let { session ->
                        val cleanupWorkspaceHookStartTime = messageTimingNow()
                        runCatching { AIToolHandler.getInstance(context).removeToolHook(session) }
                            .onFailure { AppLogger.w(TAG, "Failed to remove workspace hook", it) }
                        runCatching { session.close() }
                            .onFailure { AppLogger.w(TAG, "Failed to close workspace hook session", it) }
                        logMessageTiming(
                            stage = "delegate.cleanupWorkspaceHook",
                            startTimeMs = cleanupWorkspaceHookStartTime,
                            details = "chatId=$activeChatId"
                        )
                    }

                    val cleanupRuntimeStartTime = messageTimingNow()
                    cleanupRuntimeAfterSend(chatId, chatRuntime, turnId)
                    logMessageTiming(
                        stage = "delegate.cleanupRuntime",
                        startTimeMs = cleanupRuntimeStartTime,
                        details = "chatId=$activeChatId"
                    )

                    if (chatRuntime.activeTurnId == turnId) {
                        finalInputStateAfterSend?.let { terminalState ->
                            setChatInputProcessingState(chatId, terminalState)
                        }
                    }

                    if (shouldNotifyTurnComplete) {
                        // Group/automatic continuations wait for this signal and may send
                        // immediately. Publish it only after the chat and activity are free.
                        val updated = _turnCompleteCounterByChatId.value.toMutableMap()
                        updated[chatId] = (updated[chatId] ?: 0L) + 1L
                        _turnCompleteCounterByChatId.value = updated
                        companionCompletion.success(aiMessage.content)
                    }

                    logMessageTiming(
                        stage = "delegate.sendUserMessage.total",
                        startTimeMs = sendUserMessageStartTime,
                        details = "chatId=$activeChatId, addedUserMessage=$userMessageAdded, enableSummary=$enableSummary, persistTurn=${turnOptions.persistTurn}"
                    )
                    val currentJob = coroutineContext[Job]
                    if (currentJob != null && chatRuntime.sendJob === currentJob) {
                        chatRuntime.sendJob = null
                    }
                }
            }
            cancellationToPropagate?.let { throw it }
        }
        chatRuntime.sendJob = sendJob
        // Cover preparation, streaming and persistence, including when the display
        // turns off before the model service has started. Never keep the screen on.
        val cpu = com.ai.assistance.operit.api.chat.ActiveSendPower.acquire(context)
        sendJob.invokeOnCompletion { cause ->
            if (turnOptions.queuedMessageId != null && cause != null)
                turnOptions.onUserMessageRejected?.invoke(cause.message.orEmpty())
            cpu?.let { if (it.isHeld) it.release() }
            // A LAZY job cancelled before its body starts never reaches its finally.
            // This also closes the terminal signal for all early preparation failures.
            if (chatRuntime.activeTurnId == turnId && chatRuntime.sendJob === sendJob) {
                chatRuntime.unclaimedInput = null
                chatRuntime.sendJob = null
                cleanupRuntimeAfterSend(chatId, chatRuntime, turnId)
                if (chatRuntime.activeTurnId == turnId &&
                    (cause == null || cause is kotlinx.coroutines.CancellationException)) {
                    setChatInputProcessingState(chatId, EnhancedInputProcessingState.Idle)
                }
            }
            companionCompletion.failure(cause ?: IllegalStateException("消息轮次未完成"))
        }
        sendJob.start()
    }

    suspend fun regenerateAiMessageVariant(
        chatId: String,
        targetMessageTimestamp: Long,
        requestMessageContent: String,
        requestHistory: List<ChatMessage>,
        workspacePath: String?,
        promptFunctionType: PromptFunctionType,
        roleCardId: String,
        currentRoleName: String,
        enableThinking: Boolean,
        enableMemoryAutoUpdate: Boolean,
        maxTokens: Int,
        tokenUsageThreshold: Double,
        chatModelConfigIdOverride: String?,
        chatModelIndexOverride: Int?,
        memorySpaceIdOverride: String?,
        groupOrchestrationMode: Boolean,
        groupParticipantNamesText: String?,
        onVariantPreviewStarted: suspend (ChatMessage) -> Unit,
        onVariantReady: suspend (ChatMessage) -> Unit,
    ) {
        val chatRuntime = runtimeFor(chatId)
        if (!claimTurn(chatId)) {
            throw IllegalStateException(context.getString(R.string.chat_regenerate_busy))
        }
        val turnId = chatRuntime.turnSequence.incrementAndGet()
        chatRuntime.activeTurnId = turnId

        val currentJob = coroutineContext[Job] ?: throw IllegalStateException("Missing coroutine job")
        var serviceForTerminalCleanup: EnhancedAIService? = null
        var shouldResetInputStateToIdle = false
        chatRuntime.sendJob = currentJob
        resetCurrentTurnToolInvocationCount(chatId)
        chatRuntime.isLoading.value = true
        updateGlobalLoadingState()
        setChatInputProcessingState(
            chatId,
            EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing)),
        )
        var terminalState: EnhancedInputProcessingState? = null
        var exceptionToPropagate: Exception? = null

        try {
            val service =
                EnhancedAIService.getChatInstance(context, chatId)
                    ?: getEnhancedAiService()
                    ?: throw IllegalStateException(context.getString(R.string.message_ai_service_not_initialized))
            serviceForTerminalCleanup = service
            service.setInputProcessingState(
                EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing))
            )

            chatRuntime.stateCollectionJob?.cancel()
            chatRuntime.stateCollectionJob =
                coroutineScope.launch {
                    var lastErrorMessage: String? = null
                    service.inputProcessingState.collect { state ->
                        setChatInputProcessingState(chatId, state)

                        if (state is EnhancedInputProcessingState.Error) {
                            val msg = state.message
                            if (msg != lastErrorMessage) {
                                lastErrorMessage = msg
                                withContext(Dispatchers.Main) {
                                    showErrorMessage(msg)
                                }
                            }
                        } else {
                            lastErrorMessage = null
                        }
                    }
                }

            val (provider, modelName) =
                service.getDisplayProviderAndModelForFunction(
                    functionType = FunctionType.CHAT,
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                )

            var firstResponseElapsed: Long? = null
            val requestSentAt = System.currentTimeMillis()
            com.ai.assistance.operit.core.experience.RequestDiagnostics(context).begin(chatId, requestSentAt, roleCardId)
            val requestStartElapsed = messageTimingNow()
            val effectiveRequestMessageContent =
                if (groupOrchestrationMode &&
                    requestMessageContent.trimStart().isNotEmpty() &&
                    !requestMessageContent.trimStart().startsWith("[From user]")
                ) {
                    "[From user]\n$requestMessageContent"
                } else {
                    requestMessageContent
                }

            val responseStream =
                AIMessageManager.sendMessage(
                    enhancedAiService = service,
                    chatId = chatId,
                    messageContent = effectiveRequestMessageContent,
                    chatHistory = if (groupOrchestrationMode) com.ai.assistance.operit.core.group.GroupProvenance.forRequest(context, chatId, roleCardId, requestHistory) else requestHistory,
                    workspacePath = workspacePath,
                    promptFunctionType = promptFunctionType,
                    enableThinking = enableThinking,
                    enableMemoryAutoUpdate = enableMemoryAutoUpdate,
                    maxTokens = maxTokens,
                    tokenUsageThreshold = tokenUsageThreshold,
                    onNonFatalError = { error -> _nonFatalErrorEvent.emit(error) },
                    characterName = currentRoleName,
                    roleCardId = roleCardId,
                    currentRoleName = currentRoleName,
                    splitHistoryByRole = true,
                    groupOrchestrationMode = groupOrchestrationMode,
                    groupParticipantNamesText = groupParticipantNamesText,
                    onToolInvocation = { incrementCurrentTurnToolInvocationCount(chatId) },
                    notifyReplyOverride = if (groupOrchestrationMode) false else null,
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                    memorySpaceIdOverride = memorySpaceIdOverride,
                )

            val sharedResponseStream = if (groupOrchestrationMode) {
                com.ai.assistance.operit.core.group.GroupReplyGate.display(context, chatId, requireNotNull(roleCardId), responseStream, coroutineScope)
            } else responseStream
            chatRuntime.responseStream = sharedResponseStream

            val aiMessage =
                ChatMessage(
                    sender = "ai",
                    contentStream = sharedResponseStream,
                    timestamp = targetMessageTimestamp,
                    roleName = currentRoleName,
                    provider = provider,
                    modelName = modelName,
                    sentAt = requestSentAt,
                )
            onVariantPreviewStarted(aiMessage)

            coroutineScope {
                val revisableStream = sharedResponseStream as? TextStreamEventCarrier
                val revisionTracker = TextStreamRevisionTracker()
                val revisionMutex = Mutex()

                val revisionJob =
                    revisableStream?.let { carrier ->
                        launch {
                            carrier.eventChannel.collect { event ->
                                when (event.eventType) {
                                    TextStreamEventType.SAVEPOINT -> {
                                        revisionMutex.withLock {
                                            revisionTracker.savepoint(event.id)
                                        }
                                    }

                                    TextStreamEventType.ROLLBACK -> {
                                        val snapshot =
                                            revisionMutex.withLock {
                                                revisionTracker.rollback(event.id)?.toString()
                                            } ?: return@collect
                                        aiMessage.content = snapshot
                                    }
                                }
                            }
                        }
                    }

                sharedResponseStream.collect { chunk ->
                    if (firstResponseElapsed == null) {
                        firstResponseElapsed = messageTimingNow()
                    }
                    revisionMutex.withLock {
                        revisionTracker.append(chunk)
                    }
                }

                revisionJob?.cancelAndJoin()
                aiMessage.content =
                    revisionMutex.withLock {
                        revisionTracker.currentContent().toString()
                    }
            }

            requireSuccessfulResponse(responseStream, sharedResponseStream)

            val finalContent = transformFinalProse(chatId, aiMessage, resolveFinalContent(aiMessage))
            val usage = service.completedChatUsage()
            ChatUsageEvidence.save(context, chatId, requestSentAt, usage)

            val waitDurationMs =
                if (firstResponseElapsed != null) {
                    (firstResponseElapsed!! - requestStartElapsed).coerceAtLeast(0L)
                } else {
                    0L
                }
            val outputDurationMs =
                if (firstResponseElapsed != null) {
                    (messageTimingNow() - firstResponseElapsed!!).coerceAtLeast(0L)
                } else {
                    0L
                }

            val completedAt = System.currentTimeMillis()
            onVariantReady(
                aiMessage.withTurnMetrics(
                    inputTokens = usage.input,
                    outputTokens = usage.output,
                    cachedInputTokens = usage.messageCache,
                    sentAt = requestSentAt,
                    outputDurationMs = outputDurationMs,
                    waitDurationMs = waitDurationMs,
                ).copy(
                    content = finalContent,
                    contentStream = null,
                    completedAt = completedAt,
                )
            )
            if (!groupOrchestrationMode && finalContent.isNotBlank()) {
                withContext(Dispatchers.IO + com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(roleCardId)) {
                    DecisionCapture.onReply(context, roleCardId, chatId, targetMessageTimestamp, finalContent)
                }
            }
            terminalState = EnhancedInputProcessingState.Completed
            shouldResetInputStateToIdle = true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) {
                terminalState = EnhancedInputProcessingState.Idle
            } else {
                AppLogger.e(TAG, "单条重新生成失败", e)
                setChatInputProcessingState(
                    chatId,
                    EnhancedInputProcessingState.Error(
                        context.getString(R.string.chat_regenerate_single_failed, e.message ?: "")
                    ),
                )
            }
            exceptionToPropagate = e
        } finally {
            if (chatRuntime.activeTurnId == turnId) {
                clearCurrentTurnToolInvocationCount(chatId)
                if (chatRuntime.sendJob === currentJob) {
                    chatRuntime.sendJob = null
                }
                chatRuntime.stateCollectionJob?.cancel()
                chatRuntime.stateCollectionJob = null
                chatRuntime.responseStream = null
                chatRuntime.activeStreamingTurn = null
                if (!chatRuntime.cancellationInProgress) {
                    chatRuntime.isLoading.value = false
                    updateGlobalLoadingState()
                }
                terminalState?.let { state ->
                    setChatInputProcessingState(chatId, state)
                }
                if (shouldResetInputStateToIdle) {
                    serviceForTerminalCleanup?.setInputProcessingState(EnhancedInputProcessingState.Idle)
                    setChatInputProcessingState(chatId, EnhancedInputProcessingState.Idle)
                }
            }
        }
        exceptionToPropagate?.let { throw it }
    }

    private suspend fun notifyTurnComplete(
        chatId: String?,
        activeChatId: String?,
        service: EnhancedAIService,
        turnId: Long,
        calculateNextWindowSize: (suspend () -> Long?)? = null,
        turnOptions: ChatTurnOptions = ChatTurnOptions()
    ) {
        onTurnTokensCaptured(activeChatId, service.captureCurrentTurnTokenSnapshot())
        onTurnComplete(activeChatId, service, null, turnOptions)
        AppLogger.d(TAG, "回合统计已保存: chatId=$activeChatId, service=${service.javaClass.simpleName}")
        if (calculateNextWindowSize != null) {
            val runtime = runtimeFor(chatId)
            val finishingSend = coroutineContext[Job]
            runtime.windowEstimateJob?.cancel()
            runtime.windowEstimateJob = coroutineScope.launch(Dispatchers.IO) {
                try {
                    // This is a sibling job: wait for the send's activity/status persistence,
                    // while the send itself never waits for this expensive read-only preview.
                    finishingSend?.join()
                    coroutineContext.ensureActive()
                    val nextWindowSize = calculateNextWindowSize()
                    withContext(Dispatchers.Main.immediate) {
                        if (runtime.activeTurnId == turnId && nextWindowSize != null) {
                            onContextWindowEstimated(activeChatId, nextWindowSize)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AppLogger.w(TAG, "回复后的上下文统计未完成", failure)
                }
            }
        }
    }

    private suspend fun transformFinalProse(chatId: String?, message: ChatMessage, content: String): String {
        if (chatId == null) return content
        val role = com.ai.assistance.operit.core.group.GroupProvenance.author(context, chatId, message)
            ?: com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context).getChatMetadata(chatId)?.characterCardId
        return if (role == null) content else com.ai.assistance.operit.core.experience.RoleRules(context).transform(role, content, "output")
    }

    private suspend fun finalizeMessage(
        chatId: String?,
        aiMessageProvider: () -> ChatMessage,
        isWaifuModeEnabled: Boolean,
        skipFinalAutoRead: Boolean,
        syncWaifuMessageMetrics: suspend (ChatMessage) -> Unit,
        turnOptions: ChatTurnOptions = ChatTurnOptions()
    ) {
        val aiMessage = aiMessageProvider()
        // 优先使用共享流的全量重放缓存重建最终文本，避免完成信号早于收集协程处理尾部字符时丢字。
        val finalContent = resolveFinalContent(aiMessage)
        aiMessage.content = finalContent
        // Successful state-only/quiet turns still complete normally, but have no public
        // assistant text to store or read aloud. Their state report was committed upstream.
        if (finalContent.isBlank()) return
        val completedAt = System.currentTimeMillis()

        withContext(Dispatchers.IO) {
            if (isWaifuModeEnabled) {
                syncWaifuMessageMetrics(aiMessage.copy(completedAt = completedAt))
                forceEmitScrollToBottom(chatId)
            } else {
                // 普通模式，直接清理流
                val finalMessage =
                    aiMessage.copy(
                        content = finalContent,
                        contentStream = null,
                        completedAt = completedAt,
                    )
                withContext(Dispatchers.Main) {
                    if (turnOptions.persistTurn && chatId != null) {
                        addMessageToChat(chatId, finalMessage)
                    }
                    AppLogger.d(
                        TAG,
                        "autoRead[final] enabled=${getIsAutoReadEnabled()} skipFinalAutoRead=$skipFinalAutoRead len=${finalContent.length} preview=\"${speechPreview(finalContent)}\""
                    )
                    // 如果启用了自动朗读，则朗读完整消息
                    if (getIsAutoReadEnabled() && !skipFinalAutoRead && !turnOptions.proactiveWake) {
                        speakMessageHandler(finalContent, true)
                    }
                    forceEmitScrollToBottom(chatId)
                }
            }
        }
    }

    private fun cleanupRuntimeAfterSend(
        chatId: String,
        chatRuntime: ChatRuntime,
        turnId: Long,
    ) {
        if (chatRuntime.activeTurnId != turnId) return
        chatRuntime.streamCollectionJob = null
        chatRuntime.stateCollectionJob?.cancel()
        chatRuntime.stateCollectionJob = null
        chatRuntime.responseStream = null
        chatRuntime.activeStreamingTurn = null
        chatRuntime.currentTurnOptions = ChatTurnOptions()
        chatRuntime.requestSentAt = 0L
        chatRuntime.requestStartElapsed = 0L
        chatRuntime.firstResponseElapsed = null

        if (!chatRuntime.cancellationInProgress) {
            chatRuntime.isLoading.value = false
            updateGlobalLoadingState()
        }
        clearCurrentTurnToolInvocationCount(chatId)
    }

    /**
     * 刷新聚合后的加载状态。
     * 仅重新计算全局/按会话的加载派生值，不会直接改写具体 chat 的 isLoading。
     */
    fun refreshGlobalLoadingState() {
        updateGlobalLoadingState()
    }
}
