package com.ai.assistance.operit.data.stats

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.dao.CacheWriteEvent
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CacheWriteTimesTest {
    private val aggregate = TokenUsageModelAggregateRow(
        "ANTHROPIC", "claude-sonnet-4-6", "profile", 1, 0, 1, 0, 1, 1_000_000, 1, 1_000_000, 1, 0, 1,
    )
    private val event = CacheWriteEvent(5L, 1000L, "profile", 1_000_000L)

    private fun estimate(times: CacheWriteSplit?, user: ModelPriceSettings? = null) =
        TokenCostCalculator.currentCost(aggregate, TokenPriceResolver.resolve(aggregate.providerModel, user),
            PricingCurrency.USD, 7.0, times)

    @Test fun oneHourAndFiveMinuteWritesHaveDifferentTariffsAndCannotDoubleCount() {
        for ((hourly, price) in listOf(0L to 3.75, 400_000L to 4.65, 1_000_000L to 6.0)) {
            val split = ProviderUsageNormalizer.anthropic(JSONObject().put("cache_creation_input_tokens", 1_000_000)
                .put("cache_creation", JSONObject().put("ephemeral_5m_input_tokens", 1_000_000 - hourly)
                    .put("ephemeral_1h_input_tokens", hourly)))!!
            assertEquals(hourly, split.cacheWriteOneHourTokens)
            val window = CacheWriteTimes.split(listOf(event to split.cacheWriteOneHourTokens!!), aggregate)
            val cost = estimate(window)
            assertEquals(price, cost.knownAmount, 1e-10)
            assertEquals(0L, cost.unknownContributionCount)
            assertEquals(price, estimate(window, ModelPriceSettings(outputPricePerMillion = 4.0)).knownAmount, 1e-10)
            assertEquals(4.0, estimate(window, ModelPriceSettings(cacheWritePricePerMillion = 4.0)).knownAmount, 1e-10)
        }
    }

    @Test fun legacyOnlyAndInvalidDurationGiveOnlyTheFiveMinuteLowerEstimate() {
        for (values in listOf(emptyList(), listOf(event to 1_000_001L), listOf(event.copy(configId = "other") to 10L))) {
            val times = CacheWriteTimes.split(values, aggregate)
            assertEquals(3.75, estimate(times).knownAmount, 1e-10)
            assertEquals(1L, estimate(times).unknownContributionCount)
            assertEquals(0L, estimate(times, ModelPriceSettings(cacheWritePricePerMillion = 5.0)).unknownContributionCount)
        }
    }

    @Test fun windowsAreHalfOpenAndKeysNeverIncludeRawConfigurationNames() {
        val key = CacheWriteTimes.key(event)
        assertFalse(key.contains("profile"))
        assertNotEquals(key, CacheWriteTimes.key(event.copy(occurredAtMs = 1001)))
        val times = listOf(event to 1_000_000L)
        assertFalse(CacheWriteTimes.split(times, aggregate, 900, 1000)!!.complete)
        assertTrue(CacheWriteTimes.split(times, aggregate, 1000, 1100)!!.complete)
        assertNull(CacheWriteTimes.split(times, aggregate.copy(provider = "ANTHROPIC_GENERIC")))
    }

    @Test fun missingOutputTariffIsNotAnExplicitFreeRate() {
        val row = aggregate.copy(provider = "OTHER", model = "unpriced-test", outputTokens = 100L)
        fun result(output: Double?) = TokenCostCalculator.currentCost(row, TokenPriceResolver.resolve(row.providerModel,
            ModelPriceSettings(inputPricePerMillion = 3.0, outputPricePerMillion = output)),
            PricingCurrency.USD, 7.0)
        assertEquals(1L, result(null).unknownContributionCount)
        assertEquals(0L, result(0.0).unknownContributionCount)
        val free = ModelPriceSettings(inputPricePerMillion = 0.0, outputPricePerMillion = 0.0)
        assertEquals(0L, estimate(null, free).unknownContributionCount)
        assertEquals(0.0, estimate(null, free).knownAmount, 0.0)
    }
}
