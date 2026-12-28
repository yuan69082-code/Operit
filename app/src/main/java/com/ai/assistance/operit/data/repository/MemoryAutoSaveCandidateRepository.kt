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
    ) {
        val normalizedTimestamps =
            triggerMessageTimestamps
                .filter { it > 0L }
                .distinct()
                .sorted()
        if (chatId.isBlank() || normalizedTimestamps.isEmpty()) return
        normalizedTimestamps.forEach { timestamp ->
            enqueue(
                binding = binding,
                chatId = chatId,
                triggerMessageTimestamp = timestamp,
                sourceType = MemoryAutoSaveCandidate.SOURCE_TYPE_SELECTED_USER_MESSAGE
            )
        }
    }

    /** Unknown or stale grants stay recoverable in their original box. Do not
     * mix them into the extraction threshold or starve a newly authorized batch. */
    internal suspend fun eligible(candidates: List<MemoryAutoSaveCandidate>): List<MemoryAutoSaveCandidate> {
        val valid = mutableSetOf<Long>()
        for ((key, rows) in candidates.groupBy { it.chatId to it.taskBinding }) {
            val binding = MemoryTaskBinding.decode(key.second)
            if (binding != null && binding.current(appContext, profileId, key.first)) {
                valid.addAll(rows.map { it.id })
            } else {
                val reason = if (binding == null) MemoryTaskBinding.UNKNOWN else MemoryTaskBinding.CHANGED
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
