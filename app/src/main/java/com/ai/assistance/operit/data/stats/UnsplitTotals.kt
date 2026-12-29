package com.ai.assistance.operit.data.stats

import android.content.Context
import com.ai.assistance.operit.data.dao.TokenUsageDao
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.data.model.TokenUsageRecordEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import okio.ByteString.Companion.encodeUtf8

/**
 * Room v22 has nullable input/output but no combined total. Keep the request
 * and all billable fields in Room. An optional numeric receipt can complete
 * the token total, never the input denominator, output charge or cache split.
 */
internal class UnsplitTotals(private val values: Map<TokenUsageRecordEntity, Long>) {
    private val byModel = values.entries.groupBy { it.key.providerModel to it.key.configId }

    fun include(
        row: TokenUsageModelAggregateRow,
        base: TokenStatsTokenAggregate,
        start: Long,
        end: Long,
    ): TokenStatsTokenAggregate {
        val entries = byModel[row.providerModel to row.configId] ?: return base
        var sum = base.knownSum
        var inputs = row.totalInputKnown
        var outputs = row.outputKnown
        for ((event, total) in entries) {
            if ((event.occurredAtMs ?: continue) !in start until end) continue
            // Match toTotals: when no whole input is present, the displayed
            // lower bound already includes any individually observed reads.
            val input = event.totalInputTokens ?: if (row.totalInputKnown == 0L) event.parts() else 0L
            val extra = total - input - (event.outputTokens ?: 0L)
            if (extra < 0L) continue
            sum = TokenCostCalculator.saturatedAdd(sum, extra)
            if (event.totalInputTokens == null) inputs++
            if (event.outputTokens == null) outputs++
        }
        val known = minOf(inputs, outputs, row.requests)
        return TokenStatsTokenAggregate(sum, known, row.requests - known, row.requests)
    }

    fun addActivity(days: MutableMap<LocalDate, Long>, zone: ZoneId) {
        for ((event, total) in values) {
            val day = Instant.ofEpochMilli(event.occurredAtMs ?: continue).atZone(zone).toLocalDate()
            // The activity SQL includes incomplete inputs only when all three
            // components are present. Do not add an already counted side twice.
            val input = event.totalInputTokens ?: if (event.uncachedInputTokens != null &&
                event.cachedInputTokens != null && event.cacheWriteTokens != null) event.parts() else 0L
            val extra = total - input - (event.outputTokens ?: 0L)
            if (extra > 0L) days[day] = TokenCostCalculator.saturatedAdd(days[day] ?: 0L, extra)
        }
    }

    companion object {
        private fun TokenUsageRecordEntity.parts() =
            listOfNotNull(uncachedInputTokens, cachedInputTokens, cacheWriteTokens)
                .fold(0L, TokenCostCalculator::saturatedAdd)

        internal fun key(row: TokenUsageRecordEntity): String = with(row) {
            val digest = listOf(id, occurredAtMs, provider, model, configId, totalInputTokens,
                cachedInputTokens, outputTokens).joinToString("\u0000").encodeUtf8().sha256().hex()
            "unsplit-usage-v1-$digest"
        }

        suspend fun save(context: Context, row: TokenUsageRecordEntity, total: Long) {
            withNumericEvidence(context) { it.put(key(row), total.toString()) }
        }

        suspend fun load(context: Context, dao: TokenUsageDao, params: TokenStatsQueryParams,
            start: Long = Long.MIN_VALUE, end: Long = Long.MAX_VALUE,
            rows: List<TokenUsageModelAggregateRow>? = null): UnsplitTotals {
            if (rows != null && rows.none { it.totalInputKnown < it.requests || it.outputKnown < it.requests }) {
                return UnsplitTotals(emptyMap())
            }
            val values = withNumericEvidence(context) { store ->
                val events = dao.incompleteSplits(start, end,
                    params.providerModels?.toList().orEmpty().ifEmpty { listOf("__none__") },
                    params.providerModels == null)
                if (events.isEmpty()) return@withNumericEvidence emptyMap<TokenUsageRecordEntity, Long>()
                val keys = events.associateBy(::key)
                val numbers = store.readNumbers(keys.keys.toList())
                buildMap {
                    for ((key, total) in numbers) {
                        val event = keys[key] ?: continue
                        val input = event.totalInputTokens ?: event.parts()
                        if (total >= input && total - input >= (event.outputTokens ?: 0L)) put(event, total)
                    }
                }
            }
            return UnsplitTotals(values.orEmpty())
        }
    }
}
