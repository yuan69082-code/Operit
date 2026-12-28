package com.ai.assistance.operit.data.stats

import com.ai.assistance.operit.data.collects.PricingCurrency.*
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.data.model.BillingMode
import org.junit.Assert.*
import org.junit.Test

class MixedCurrencyPricingTest {
    private val row = TokenUsageModelAggregateRow("ANTHROPIC", "claude-sonnet-4-6", "test",
        1, 0, 1, 0, 1, 1_000_000, 1, 1_000_000, 1, 0, 1)
    private val key = row.providerModel
    private val manual = ModelPriceSettings(currency = CNY, outputPricePerMillion = 98.0)

    @Test fun inheritedDollarRatesRemainDollarsAfterEditingOnlyYuanOutput() {
        val price = TokenPriceResolver.resolve(key, manual)
        fun cost(hours: Long, rate: Double) = TokenCostCalculator.currentCost(
            row, price, CNY, rate, CacheWriteSplit(hours, true))
        assertEquals(42.0, cost(1_000_000, 7.0).knownAmount, 1e-8)
        assertEquals(43.2, cost(1_000_000, 7.2).knownAmount, 1e-8)
        assertEquals(26.25, cost(0, 7.0).knownAmount, 1e-8)
        val mixed = TokenCostCalculator.currentCost(row.copy(outputTokens = 1_000_000),
            price, CNY, 7.0, CacheWriteSplit(1_000_000, true))
        assertEquals(140.0, mixed.knownAmount, 1e-8)
        assertEquals(mapOf(USD to 6.0, CNY to 98.0), mixed.originalCurrencyAmounts)
        assertEquals(0L, mixed.unknownContributionCount)
    }

    @Test fun explicitYuanWriteWinsOverTheBuiltInTariff() {
        val manualWrite = TokenPriceResolver.resolve(key, manual.copy(cacheWritePricePerMillion = 9.0))
        val result = TokenCostCalculator.currentCost(row, manualWrite, CNY, 7.0, CacheWriteSplit(1_000_000, true))
        assertEquals(9.0, result.knownAmount, 1e-8)
    }

    @Test fun modelCurrencySurvivesAConfigOverrideAndEqualNumbersAreNotEqualPrices() {
        val provider = ModelPriceSettings(currency = USD, inputPricePerMillion = 3.0, cacheWritePricePerMillion = 3.0)
        val config = manual.copy(cachedInputPricePerMillion = 3.0)
        val prefs = TokenPriceSettingsSnapshot(mapOf(key to provider), mapOf(tokenPriceConfigKey(key, "test") to config))
        val price = TokenPriceResolver.resolve(key, prefs.settingFor(key, "test"))
        val mixed = row.copy(uncachedInputTokens = 1_000_000, cachedInputTokens = 1_000_000, totalInputTokens = 3_000_000)
        val result = TokenCostCalculator.currentCost(mixed, price, CNY, 7.0)
        assertEquals(45.0, result.knownAmount, 1e-8)
        assertEquals(mapOf(USD to 6.0, CNY to 3.0), result.originalCurrencyAmounts)
    }

    @Test fun requestPriceInheritsTheOriginalCurrency() {
        val provider = ModelPriceSettings(billingMode = BillingMode.COUNT, currency = USD, pricePerRequest = 2.0)
        val prefs = TokenPriceSettingsSnapshot(mapOf(key to provider), mapOf(tokenPriceConfigKey(key,"test") to manual))
        val result = TokenCostCalculator.currentCost(row, TokenPriceResolver.resolve(key, prefs.settingFor(key,"test")), CNY, 7.0)
        assertEquals(14.0, result.knownAmount, 1e-8)
    }
}
