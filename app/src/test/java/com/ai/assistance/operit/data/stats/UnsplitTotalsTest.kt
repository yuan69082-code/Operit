package com.ai.assistance.operit.data.stats

import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.data.model.TokenUsageRecordEntity
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class UnsplitTotalsTest {
    private val event = TokenUsageRecordEntity(id = 7L, occurredAtMs = 100L, configId = "private",
        provider = "GOOGLE", model = "test", requestCount = 1L, cachedInputTokens = 600L, cacheWriteTokens = 0L)
    private val row = TokenUsageModelAggregateRow("GOOGLE", "test", "private",
        1, 0, 0, 600, 1, 0, 1, 0, 0, 0, 0)
    private val summary = TokenStatsTokenAggregate(600, 0, 1, 1)

    @Test fun knownReadsNeverAddToTheTotalTwice() {
        val evidence = UnsplitTotals(mapOf(event to 1140L))
        assertEquals(TokenStatsTokenAggregate(1140, 1, 0, 1), evidence.include(row, summary, 100, 101))
        val days = mutableMapOf<LocalDate, Long>()
        evidence.addActivity(days, ZoneOffset.UTC)
        assertEquals(1140L, days[LocalDate.ofEpochDay(0)])
        assertEquals(summary, evidence.include(row, summary, 0, 100))
        assertEquals(summary, evidence.include(row.copy(configId = "other"), summary, 0, 101))
        assertEquals(summary, evidence.include(row.copy(provider = "VERTEX_AI"), summary, 0, 101))
        assertEquals(summary, UnsplitTotals(emptyMap()).include(row, summary, 0, 101))
        assertFalse(UnsplitTotals.key(event).contains("private"))
        assertNotEquals(UnsplitTotals.key(event), UnsplitTotals.key(event.copy(id = 8L)))
    }

    @Test fun completeAndPartialRowsShareOneModelWithoutChangingPricingInputs() {
        val events = mapOf(event to 1140L, event.copy(id = 8, cachedInputTokens = null) to 1140L)
        val mixed = row.copy(requests = 4L, totalInputTokens = 2040L, totalInputKnown = 2L,
            outputTokens = 170L, outputKnown = 2L, cachedInputTokens = 1200L, cachedInputKnown = 2L)
        val base = TokenStatsTokenAggregate(2210, 2, 2, 4)
        assertEquals(TokenStatsTokenAggregate(4490, 4, 0, 4), UnsplitTotals(events).include(mixed, base, 0, 101))
        assertEquals(TokenStatsTokenAggregate(3350, 3, 1, 4),
            UnsplitTotals(events - event).include(mixed, base, 0, 101))
    }

    @Test fun aKnownSideIsAlreadyInTheActivityAndModelSum() {
        val partial = event.copy(totalInputTokens = 1040L)
        val evidence = UnsplitTotals(mapOf(partial to 1140L))
        val base = summary.copy(knownSum = 1040L)
        val known = row.copy(totalInputTokens = 1040L, totalInputKnown = 1)
        assertEquals(TokenStatsTokenAggregate(1140, 1, 0, 1), evidence.include(known, base, 0, 101))
        val days = mutableMapOf(LocalDate.ofEpochDay(0) to 1040L)
        evidence.addActivity(days, ZoneOffset.UTC)
        assertEquals(1140L, days.values.single())
    }
}
