package com.ai.assistance.operit.data.stats

import android.content.Context
import com.ai.assistance.operit.core.experience.RequestEvidenceStore
import com.ai.assistance.operit.data.dao.CacheWriteEvent
import com.ai.assistance.operit.data.dao.TokenUsageDao
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8

/** Optional evidence for the one built-in tariff with separate TTLs. A v22
 * restore without this evidence still has the exact total write count. */
internal object CacheWriteTimes {
    const val MODEL = "ANTHROPIC:claude-sonnet-4-6"

    fun key(row: CacheWriteEvent): String = with(row) {
        val digest = "$configId:$id:$occurredAtMs:$cacheWriteTokens".encodeUtf8().sha256().hex()
        "sonnet-write-v1-$digest"
    }

    suspend fun save(context: Context, row: CacheWriteEvent, oneHour: Long) {
        if (oneHour !in 0L..row.cacheWriteTokens) return
        guarded(context) { it.put(key(row), oneHour.toString()) }
    }

    suspend fun load(context: Context, dao: TokenUsageDao, rows: List<TokenUsageModelAggregateRow>,
        start: Long = Long.MIN_VALUE, end: Long = Long.MAX_VALUE): List<Pair<CacheWriteEvent, Long>> {
        if (rows.none { it.providerModel == MODEL && it.cacheWriteTokens > 0 }) return emptyList()
        return guarded(context) { store ->
            val byKey = dao.sonnetCacheWrites(start, end).associateBy(::key)
            store.readNumbers(byKey.keys.toList()).mapNotNull { (key, count) ->
                byKey[key]?.takeIf { count in 0L..it.cacheWriteTokens }?.let { it to count }
            }
        }.orEmpty()
    }

    fun split(rows: List<Pair<CacheWriteEvent, Long>>, usage: TokenUsageModelAggregateRow,
        start: Long = Long.MIN_VALUE, end: Long = Long.MAX_VALUE): CacheWriteSplit? {
        if (usage.providerModel != MODEL || usage.cacheWriteTokens <= 0) return null
        var remaining = usage.cacheWriteTokens
        var longer = 0L
        for ((event, hour) in rows) {
            if (event.configId != usage.configId || event.occurredAtMs !in start until end) continue
            if (event.cacheWriteTokens !in 1..remaining || hour !in 0..event.cacheWriteTokens)
                return CacheWriteSplit(0, false)
            remaining -= event.cacheWriteTokens
            longer += hour
        }
        return CacheWriteSplit(longer, remaining == 0L)
    }

    private suspend fun <T> guarded(context: Context, operation: suspend (RequestEvidenceStore) -> T): T? =
        withContext(Dispatchers.IO) {
            try {
                operation(RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppLogger.w("CacheWriteTimes", "Write duration unavailable")
                null
            }
        }
}
