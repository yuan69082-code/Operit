package com.ai.assistance.operit.api.chat.library

import android.content.Context
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.MemoryAutoSaveCandidate
import com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences
import com.ai.assistance.operit.data.preferences.preferencesManager
import com.ai.assistance.operit.data.repository.MemoryAutoSaveCandidateRepository
import com.ai.assistance.operit.data.repository.MemoryTaskBinding
import com.ai.assistance.operit.data.repository.SelectedMemoryOriginal
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MemoryAutoSaveScheduler(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "MemoryAutoSaveScheduler"
        private const val LOOP_TICK_MS = 60 * 1000L
        const val DEFAULT_POLL_INTERVAL_MS =
            MemorySearchSettingsPreferences.DEFAULT_AUTO_SAVE_INTERVAL_MINUTES * 60 * 1000L
        private const val MAX_MESSAGES_PER_BATCH = 48
        private const val MAX_CANDIDATES_PER_RUN_PER_CHAT = 20
        private const val MIN_TOTAL_CANDIDATES_TO_EXTRACT = 5
        private const val MISSING_ORIGINAL = "未读到选中的用户原话，尚未提供给整理模型。"
        private const val UNVERIFIED_GROUP_ORIGINAL =
            "无法核对所选群聊原话或版本，已保留候选，未交给整理模型。如需使用当前内容，请重新选择这条发言。"

        @Volatile
        private var instance: MemoryAutoSaveScheduler? = null

        fun getInstance(): MemoryAutoSaveScheduler? = instance
    }

    private val isRunning = AtomicBoolean(false)
    @Volatile
    private var loopJob: Job? = null
    @Volatile
    private var transferJob: Job? = null

    private val nextRunAtMsByProfileId = ConcurrentHashMap<String, Long>()
    private val dailyCollector = com.ai.assistance.operit.core.memory.DailyMemoryCollector(context)

    fun start() {
        if (loopJob?.isActive == true) return
        instance = this
        // Imports do not invoke the model. Do not put them behind helper generation,
        // index repair or the minute-long collection sleep; all use the same app lifetime.
        if (transferJob?.isActive != true) transferJob = scope.launch(Dispatchers.IO) {
            val transfer = com.ai.assistance.operit.core.memory.DailyMemoryTransfer(context)
            val store = com.ai.assistance.operit.core.memory.DailyMemoryStore(context)
            var actorOffset = 0
            while (isActive) {
                var progressed = false
                try {
                    var actors = store.actors(actorOffset)
                    if (actors.isEmpty()) { actorOffset = 0; actors = store.actors() }
                    for (config in actors) {
                        actorOffset++
                        try {
                            if (transfer.runBatch(config.getString("actor")) > 0) progressed = true
                        } catch (e: CancellationException) { throw e
                        } catch (e: Exception) {
                            AppLogger.e(TAG, "历史搬运暂缓，保留断点；其他助手仍可继续", e)
                        }
                    }
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    AppLogger.e(TAG, "历史搬运轮询未完成，保留已有进度", e)
                }
                delay(if (progressed) 1_000L else 15_000L)
            }
        }
        loopJob =
            scope.launch(Dispatchers.IO) {
                AppLogger.d(TAG, "长期记忆自动保存轮询器已启动")
                while (isActive) {
                    delay(LOOP_TICK_MS)
                    runOnce()
                }
            }
    }

    fun getMinutesUntilNextRun(
        profileId: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val target = getOrInitNextRunAtMs(profileId, nowMs)
        val remainingMs = (target - nowMs).coerceAtLeast(0L)
        return ((remainingMs + 60_000L - 1L) / 60_000L).coerceAtLeast(0L)
    }

    suspend fun runOnce() {
        if (!isRunning.compareAndSet(false, true)) {
            AppLogger.d(TAG, "上一轮长期记忆自动保存仍在运行，跳过本轮")
            return
        }
        try {
            dailyCollector.tick()
            scanAndProcessCandidates()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "记忆后台本轮未完成，保留已提交内容和进度，下轮检查", e)
        } finally {
            isRunning.set(false)
        }
    }

    private suspend fun scanAndProcessCandidates() {
        val profileIds = preferencesManager.memorySpaceListFlow.first()
        if (profileIds.isEmpty()) return

        val toolHandler = AIToolHandler.getInstance(context)
        val memoryService =
            EnhancedAIService.getAIServiceForFunction(context, FunctionType.MEMORY)
        val chatContentDao = AppDatabase.getDatabase(context).chatContentDao()
        val nowMs = System.currentTimeMillis()
        val dailyStore = com.ai.assistance.operit.core.memory.DailyMemoryStore(context)

        for (profileId in profileIds) {
            val intervalMs = intervalMsForProfile(profileId)
            val nextRunAtMs = getOrInitNextRunAtMs(profileId, nowMs)
            if (nowMs < nextRunAtMs) {
                continue
            }

            val repository = MemoryAutoSaveCandidateRepository(context, profileId)
            // Retain old candidates for the explicit migration audit, but never
            // let the retired automatic writer race the daily pool for this chat.
            // Filter per chat: an old shared profile can contain other assistants.
            val eligible = repository.eligible(repository.getPendingAndFailedCandidates()
                .filter { dailyStore.routesChat(it.chatId) == null })
            // A selected row whose original was missing during a previous run
            // was already part of a full batch. Let it finish when it reappears.
            val allCandidates = if (eligible.size >= MIN_TOTAL_CANDIDATES_TO_EXTRACT) eligible
                else eligible.filter { it.attemptCount > 0 && MemoryAutoSaveCandidate.isSelectedUserMessageSource(it.sourceType) }
            if (allCandidates.isEmpty()) {
                val nextRunAt = System.currentTimeMillis() + intervalMs
                AppLogger.d(
                    TAG,
                    "候选总条数不足，继续累计并重置下次执行时间: profileId=$profileId, totalCandidates=${eligible.size}, nextRunAt=$nextRunAt"
                )
                scheduleNextRun(profileId, nextRunAt)
                continue
            }
            val groupedCandidates =
                allCandidates
                    .groupBy { it.chatId }
                    .filterKeys { it.isNotBlank() }

            if (groupedCandidates.isEmpty()) {
                scheduleNextRun(profileId, System.currentTimeMillis() + intervalMs)
                continue
            }

            AppLogger.d(
                TAG,
                "开始处理长期记忆候选: profileId=$profileId, chats=${groupedCandidates.size}"
            )

            for ((chatId, candidates) in groupedCandidates) {
                val orderedCandidates =
                    candidates.sortedWith(
                        // A full batch of unavailable originals must not monopolize every poll.
                        compareBy<MemoryAutoSaveCandidate> {
                            if (it.status == MemoryAutoSaveCandidate.STATUS_FAILED &&
                                (it.lastError == MISSING_ORIGINAL || it.lastError == UNVERIFIED_GROUP_ORIGINAL)
                            ) it.attemptCount else 0
                        }.thenBy { it.triggerMessageTimestamp }
                            .thenBy { it.createdAt.time }
                    )
                // Keep the next run eligible. E.g. 21 selected originals become
                // 16 + 5, instead of stranding one row below the normal threshold.
                val remainder = orderedCandidates.size - MAX_CANDIDATES_PER_RUN_PER_CHAT
                val batchSize = if (remainder in 1 until MIN_TOTAL_CANDIDATES_TO_EXTRACT &&
                    orderedCandidates.any { MemoryAutoSaveCandidate.isSelectedUserMessageSource(it.sourceType) }
                ) orderedCandidates.size - MIN_TOTAL_CANDIDATES_TO_EXTRACT else MAX_CANDIDATES_PER_RUN_PER_CHAT
                val batchCandidates = orderedCandidates.take(batchSize)
                val selectedUserCandidates =
                    batchCandidates.filter {
                        MemoryAutoSaveCandidate.isSelectedUserMessageSource(it.sourceType)
                    }
                val automaticCandidates =
                    batchCandidates.filterNot {
                        MemoryAutoSaveCandidate.isSelectedUserMessageSource(it.sourceType)
                    }

                if (selectedUserCandidates.isNotEmpty()) {
                    processChatCandidateGroup(
                        profileId = profileId,
                        chatId = chatId,
                        candidates = selectedUserCandidates,
                        repository = repository,
                        chatContentDao = chatContentDao,
                        toolHandler = toolHandler,
                        memoryService = memoryService
                    )
                }
                if (automaticCandidates.isNotEmpty()) {
                    processChatCandidateGroup(
                        profileId = profileId,
                        chatId = chatId,
                        candidates = automaticCandidates,
                        repository = repository,
                        chatContentDao = chatContentDao,
                        toolHandler = toolHandler,
                        memoryService = memoryService
                    )
                }
            }
            scheduleNextRun(profileId, System.currentTimeMillis() + intervalMs)
        }
    }

    private fun intervalMsForProfile(profileId: String): Long {
        val minutes = MemorySearchSettingsPreferences(context, profileId).loadAutoSaveIntervalMinutes()
        return minutes * 60_000L
    }

    private fun getOrInitNextRunAtMs(
        profileId: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        nextRunAtMsByProfileId[profileId]?.takeIf { it > 0L }?.let { return it }
        val preferences = MemorySearchSettingsPreferences(context, profileId)
        val persisted = preferences.loadNextAutoSaveRunAtMs().takeIf { it > 0L }
        val target = persisted ?: (nowMs + intervalMsForProfile(profileId))
        scheduleNextRun(profileId, target)
        return target
    }

    private fun scheduleNextRun(profileId: String, nextRunAtMs: Long) {
        val normalized = nextRunAtMs.coerceAtLeast(0L)
        nextRunAtMsByProfileId[profileId] = normalized
        MemorySearchSettingsPreferences(context, profileId).saveNextAutoSaveRunAtMs(normalized)
    }

    private suspend fun processChatCandidateGroup(
        profileId: String,
        chatId: String,
        candidates: List<MemoryAutoSaveCandidate>,
        repository: MemoryAutoSaveCandidateRepository,
        chatContentDao: com.ai.assistance.operit.data.dao.ChatContentDao,
        toolHandler: AIToolHandler,
        memoryService: com.ai.assistance.operit.api.chat.llmprovider.AIService
    ) {
        if (candidates.isEmpty()) return

        val isSelectedUserBatch =
            candidates.all {
                MemoryAutoSaveCandidate.isSelectedUserMessageSource(it.sourceType)
            }
        var candidateIds = candidates.map { it.id }
        val grant = candidates.map { MemoryTaskBinding.decode(it.taskBinding) }.distinct().singleOrNull()
        val groupSelection = isSelectedUserBatch && grant?.group != null
        if (groupSelection) {
            if (!repository.claimGroupSelection(candidates)) return
        } else repository.markProcessing(candidateIds)

        try {
            val binding = requireNotNull(grant) { MemoryTaskBinding.UNKNOWN }
            binding.requireCurrent(context, profileId, chatId)
            val messages =
                if (isSelectedUserBatch) {
                    val selectedMessages =
                        withContext(Dispatchers.IO) {
                            candidates.map { candidate ->
                                val entity = chatContentDao.getMessageByTimestamp(
                                    chatId = chatId,
                                    timestamp = candidate.triggerMessageTimestamp
                                )
                                val row = entity?.toChatMessage()
                                // A later edit can reuse both timestamp and variant number.
                                // Only the exact version chosen for this group member may be cited.
                                val selected = if (groupSelection) SelectedMemoryOriginal.decode(candidate.taskBinding) else null
                                val variant = if (groupSelection) selected?.variant else row?.selectedVariantIndex
                                val original = when {
                                    row == null || row.sender != "user" || variant == null -> null
                                    variant == 0 -> row.copy(selectedVariantIndex = 0)
                                    else -> chatContentDao.getVariantForMessage(chatId, row.timestamp, variant)
                                        ?.let { row.copy(content = it.content, selectedVariantIndex = variant) }
                                }
                                candidate.id to original?.takeIf {
                                    it.content.isNotBlank() && (!groupSelection ||
                                        (entity != null && it.timestamp == candidate.triggerMessageTimestamp &&
                                            selected?.matches(entity.messageId, chatId, it) == true))
                                }
                            }
                        }
                    binding.requireCurrent(context, profileId, chatId)
                    val missing = selectedMessages.filter { it.second == null }.map { it.first }
                    if (missing.isNotEmpty()) {
                        repository.markFailed(missing, if (groupSelection) UNVERIFIED_GROUP_ORIGINAL else MISSING_ORIGINAL)
                        candidateIds = candidateIds - missing.toSet()
                        if (candidateIds.isEmpty()) return
                    }
                    selectedMessages.mapNotNull { it.second }.sortedBy { it.timestamp }
                } else {
                    val latestTriggerTimestamp = candidates.maxOf { it.triggerMessageTimestamp }
                    withContext(Dispatchers.IO) {
                        chatContentDao.getMessagesForChatBeforeTimestampDesc(
                            chatId = chatId,
                            maxTimestamp = latestTriggerTimestamp,
                            limit = MAX_MESSAGES_PER_BATCH
                        )
                    }.asReversed().map { it.toChatMessage() }
                }

            binding.requireCurrent(context, profileId, chatId)
            if (messages.isEmpty()) {
                AppLogger.w(TAG, "未找到候选对应消息，直接清理候选: profileId=$profileId, chatId=$chatId")
                repository.deleteCandidates(candidateIds)
                return
            }

            val conversationHistory =
                messages
                    .filter { message -> message.sender == "user" || message.sender == "ai" }
                    .map { message ->
                        val role =
                            if (message.sender == "user") {
                                "user"
                            } else {
                            "assistant"
                            }
                        role to message.content
                    }

            if (conversationHistory.isEmpty() || conversationHistory.none { it.first == "user" }) {
                AppLogger.w(TAG, "候选消息缺少有效用户上下文，直接清理候选: profileId=$profileId, chatId=$chatId")
                repository.deleteCandidates(candidateIds)
                return
            }

            val memoryContent =
                if (isSelectedUserBatch) {
                    conversationHistory
                        .filter { it.first == "user" }
                        .joinToString("\n\n") { it.second }
                        .trim()
                } else {
                    conversationHistory.lastOrNull { (role, content) ->
                        role == "assistant" && content.isNotBlank()
                    }?.second.orEmpty()
                }

            if (memoryContent.isBlank()) {
                AppLogger.w(TAG, "候选消息缺少可写入的记忆内容，直接清理候选: profileId=$profileId, chatId=$chatId")
                repository.deleteCandidates(candidateIds)
                return
            }

            val source = com.ai.assistance.operit.data.repository.MemoryHistory.SourceWindow
                .capture(chatId, messages).copy(binding = binding)
            if (isSelectedUserBatch) {
                // A manual selection is already bounded by the per-chat batch.
                // Every row being acknowledged must have a key in this analysis.
                check(source.messages.size == candidateIds.size)
                MemoryLibrary.saveMemoryWindowNow(
                    context, toolHandler, conversationHistory, memoryContent, memoryService,
                    profileIdOverride = profileId, analysisHistoryLimit = source.messages.size, sourceWindow = source
                )
            } else {
                MemoryLibrary.saveMemoryNow(
                    context, toolHandler, conversationHistory, memoryContent, memoryService,
                    profileIdOverride = profileId, sourceWindow = source
                )
            }
            repository.deleteCandidates(candidateIds)
            AppLogger.d(
                TAG,
                "长期记忆候选处理成功: profileId=$profileId, chatId=$chatId, candidates=${candidateIds.size}"
            )
        } catch (e: Exception) {
            if (e is CancellationException) {
                repository.markPending(candidateIds)
                throw e
            }
            AppLogger.e(TAG, "长期记忆候选处理失败: profileId=$profileId, chatId=$chatId", e)
            repository.markFailed(candidateIds, e.message ?: e.javaClass.simpleName)
        }
    }
}
