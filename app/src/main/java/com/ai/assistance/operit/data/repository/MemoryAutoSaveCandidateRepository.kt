package com.ai.assistance.operit.data.repository

import android.content.Context
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.model.MemoryAutoSaveCandidate
import com.ai.assistance.operit.data.model.MemoryAutoSaveCandidate_
import io.objectbox.Box
import io.objectbox.kotlin.boxFor
import java.util.Date

class MemoryAutoSaveCandidateRepository(
    context: Context,
    private val profileId: String
) {
    private val appContext = context.applicationContext
    private val store by lazy { ObjectBoxManager.get(appContext, profileId) }
    private val candidateBox: Box<MemoryAutoSaveCandidate> by lazy { store.boxFor() }

    internal suspend fun enqueue(
        binding: MemoryTaskBinding,
        chatId: String,
        triggerMessageTimestamp: Long,
        sourceType: String = MemoryAutoSaveCandidate.SOURCE_TYPE_REPLY_FINALIZED_AUTO
    ): Long {
        binding.requireCurrent(appContext, profileId, chatId)
        val daily = com.ai.assistance.operit.core.memory.DailyMemoryStore(appContext)
        if (binding.group != null && daily.legacyRetired(profileId)) {
            // A group is never a private chat trigger. Explicit daily selections
            // have their own verified source writer, automatic replies do not.
            require(!MemoryAutoSaveCandidate.isSelectedUserMessageSource(sourceType)) {
                "请在群聊里重新选择接收发言的助手。"
            }
            return 0L
        }
        daily.routesChat(chatId)?.let { actor ->
            require(binding.actor == actor && binding.group == null) { MemoryTaskBinding.CHANGED }
            if (MemoryAutoSaveCandidate.isSelectedUserMessageSource(sourceType))
                com.ai.assistance.operit.core.memory.DailyMemoryCapture(appContext)
                    .select(actor, chatId, triggerMessageTimestamp, System.currentTimeMillis())
            // Automatic capture is already part of the durable message save.
            // Zero is the documented routed result, not a formal-memory receipt.
            return 0L
        }
        val now = Date()
        val candidate =
            MemoryAutoSaveCandidate(
                chatId = chatId,
                triggerMessageTimestamp = triggerMessageTimestamp,
                createdAt = now,
                updatedAt = now,
                status = MemoryAutoSaveCandidate.STATUS_PENDING,
                taskBinding = binding.encode(),
                sourceType = sourceType
            )
        return candidateBox.put(candidate)
    }

    internal suspend fun enqueueSelectedUserMessages(
        binding: MemoryTaskBinding,
        chatId: String,
        triggerMessageTimestamps: List<Long>
    ): Boolean {
        val normalizedTimestamps =
            triggerMessageTimestamps
                .filter { it > 0L }
                .distinct()
                .sorted()
        require(chatId.isNotBlank() && normalizedTimestamps.isNotEmpty())
        binding.requireCurrent(appContext, profileId, chatId)
        val daily = com.ai.assistance.operit.core.memory.DailyMemoryStore(appContext)
        val actor = daily.routesChat(chatId)
        if (actor != null) {
            require(binding.group == null && actor == binding.actor) { MemoryTaskBinding.CHANGED }
            val capture = com.ai.assistance.operit.core.memory.DailyMemoryCapture(appContext)
            val now = System.currentTimeMillis()
            normalizedTimestamps.forEach { capture.select(actor, chatId, it, now) }
            return true
        }
        require(!daily.legacyRetired(profileId)) { "当前库不能接收旧队列，请重新选择整理去向。" }
        val grant = binding.encode()
        candidateBox.put(normalizedTimestamps.map { at ->
            MemoryAutoSaveCandidate(chatId = chatId, triggerMessageTimestamp = at, taskBinding = grant,
                sourceType = MemoryAutoSaveCandidate.SOURCE_TYPE_SELECTED_USER_MESSAGE)
        })
        return false
    }

    /** Unknown or stale grants stay recoverable in their original box. Do not
     * mix them into the extraction threshold or starve a newly authorized batch. */
    internal suspend fun eligible(candidates: List<MemoryAutoSaveCandidate>): List<MemoryAutoSaveCandidate> {
        val valid = mutableSetOf<Long>()
        val retired = candidates.isNotEmpty() &&
            com.ai.assistance.operit.core.memory.DailyMemoryStore(appContext).legacyRetired(profileId)
        for ((key, rows) in candidates.groupBy { it.chatId to it.taskBinding }) {
            val binding = MemoryTaskBinding.decode(key.second)
            if (!retired && binding != null && binding.current(appContext, profileId, key.first)) {
                valid.addAll(rows.map { it.id })
            } else {
                val reason = when {
                    binding == null -> MemoryTaskBinding.UNKNOWN
                    retired && binding.group != null -> "此库已启用当日整理。旧候选保留，请在群聊里重新选择接收助手。"
                    else -> MemoryTaskBinding.CHANGED
                }
                markFailed(rows.filterNot { it.status == MemoryAutoSaveCandidate.STATUS_FAILED && it.lastError == reason }
                    .map { it.id }, reason)
            }
        }
        return candidates.filter { it.id in valid }
    }

    fun getPendingAndFailedCandidates(): List<MemoryAutoSaveCandidate> {
        return candidateBox
            .query(
                MemoryAutoSaveCandidate_.status
                    .equal(MemoryAutoSaveCandidate.STATUS_PENDING)
                    .or(
                        MemoryAutoSaveCandidate_.status.equal(
                            MemoryAutoSaveCandidate.STATUS_FAILED
                        )
                    )
            )
            .build()
            .find()
            .sortedBy { it.createdAt.time }
    }

    fun countPendingAndFailedChats(): Int {
        return getPendingAndFailedCandidates()
            .map { it.chatId }
            .filter { it.isNotBlank() }
            .distinct()
            .size
    }

    fun countPendingAndFailedCandidates(): Int {
        return getPendingAndFailedCandidates().size
    }

    /** The queue holds unfinished work, including a batch currently being sent.
     * Consult the indexed chat, without making processing rows runnable again. */
    internal fun selectedTimes(binding: MemoryTaskBinding): Set<Long> {
        require(binding.profile == profileId)
        return candidateBox.query(MemoryAutoSaveCandidate_.chatId.equal(
            binding.chat, io.objectbox.query.QueryBuilder.StringOrder.CASE_SENSITIVE
        )).build().use { query ->
            query.find().asSequence().filter {
                it.chatId == binding.chat && MemoryAutoSaveCandidate.isSelectedUserMessageSource(it.sourceType) &&
                    MemoryTaskBinding.decode(it.taskBinding) == binding
            }.map { it.triggerMessageTimestamp }.toSet()
        }
    }

    fun markProcessing(candidateIds: List<Long>) {
        if (candidateIds.isEmpty()) return
        val now = Date()
        val candidates = candidateIds.mapNotNull { candidateBox.get(it) }
        candidates.forEach { candidate ->
            candidate.status = MemoryAutoSaveCandidate.STATUS_PROCESSING
            candidate.updatedAt = now
            candidate.lastError = ""
        }
        candidateBox.put(candidates)
    }

    fun markPending(candidateIds: List<Long>) {
        if (candidateIds.isEmpty()) return
        val now = Date()
        val candidates = candidateIds.mapNotNull { candidateBox.get(it) }
        candidates.forEach { candidate ->
            candidate.status = MemoryAutoSaveCandidate.STATUS_PENDING
            candidate.updatedAt = now
            candidate.lastError = ""
        }
        candidateBox.put(candidates)
    }

    fun deleteCandidates(candidateIds: List<Long>) {
        if (candidateIds.isEmpty()) return
        candidateIds.forEach { candidateBox.remove(it) }
    }

    fun markFailed(candidateIds: List<Long>, errorMessage: String) {
        if (candidateIds.isEmpty()) return
        val now = Date()
        val normalizedError = errorMessage.take(500)
        val candidates = candidateIds.mapNotNull { candidateBox.get(it) }
        candidates.forEach { candidate ->
            candidate.status = MemoryAutoSaveCandidate.STATUS_FAILED
            candidate.attemptCount += 1
            candidate.lastError = normalizedError
            candidate.updatedAt = now
        }
        candidateBox.put(candidates)
    }
}
