package com.ai.assistance.operit.data.stats

import android.content.Context
import com.ai.assistance.operit.core.experience.RequestEvidenceStore
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Optional local evidence in the existing request store. Old clients, archives
 * and devices without a receipt still see the original message contract. */
internal object ChatUsageEvidence {
    suspend fun save(context: Context, chat: String, sentAt: Long, usage: ChatTurnUsage) {
        if (usage.steps.isEmpty() || sentAt <= 0L || chat.isBlank()) return
        access(context) { store ->
            val key = ChatUsageReceipt.key(chat, sentAt, usage.input, usage.output, usage.messageCache)
            store.put(key, ChatUsageReceipt.encode(usage))
        }
    }

    suspend fun read(context: Context, chat: String, message: ChatMessage): ChatTurnUsage? {
        if (message.sentAt <= 0L || chat.isBlank()) return null
        return access(context) { store ->
            with(message) {
                val key = ChatUsageReceipt.key(chat, sentAt, inputTokens, outputTokens, cachedInputTokens)
                store.get(key)?.let { ChatUsageReceipt.decode(it, inputTokens, outputTokens, cachedInputTokens) }
            }
        }
    }

    private suspend fun <T> access(context: Context, action: (RequestEvidenceStore) -> T): T? =
        withContext(Dispatchers.IO) {
            try {
                action(RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppLogger.w("ChatUsage", "Local usage receipt unavailable")
                null
            }
        }
}
