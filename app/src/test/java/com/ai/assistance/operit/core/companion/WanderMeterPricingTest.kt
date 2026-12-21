package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.model.BillingMode
import com.ai.assistance.operit.data.model.TokenUsageRecordEntity
import com.ai.assistance.operit.data.stats.PricingSource
import com.ai.assistance.operit.data.stats.ResolvedTokenPricing
import org.junit.Assert.*
import org.junit.Test

class WanderMeterPricingTest {
    private val price = ResolvedTokenPricing(BillingMode.TOKEN, PricingCurrency.USD,
        2.0, 1.0, 3.0, 4.0, 0.01, PricingSource.USER)
    private val usage = TokenUsageRecordEntity(occurredAtMs = 0L, configId = "a",
        provider = "test", model = "model", requestCount = 1,
        uncachedInputTokens = 100, cachedInputTokens = 50, cacheWriteTokens = 20,
        totalInputTokens = 170, outputTokens = 10)

    @Test fun separateCacheRatesAndOutputUseTheStatsExchangeRate() {
        val pricing = WanderMeterPricing(price, 7.2)
        assertEquals((200 + 50 + 60 + 40) * 7.2 / 1_000_000, pricing.amount(usage)!!, 1e-12)
        assertNull(pricing.amount(usage.copy(cachedInputTokens = null)))
        assertNull(pricing.amount(usage.copy(outputTokens = null)))
        assertNull(pricing.amount(null))
    }

    @Test fun equalInputPricesNeedOnlyTheTotalInput() {
        val pricing = WanderMeterPricing(price.copy(currency = PricingCurrency.CNY,
            cachedInputPricePerMillion = 2.0, cacheWritePricePerMillion = 2.0), 7.2)
        val partial = usage.copy(cachedInputTokens = null, uncachedInputTokens = null, cacheWriteTokens = null)
        assertEquals(380.0 / 1_000_000, pricing.amount(partial)!!, 1e-12)
    }

    @Test fun exactBudgetIsNotExceededByCurrencyConversion() {
        val pricing = WanderMeterPricing(price.copy(billingMode = BillingMode.COUNT, pricePerRequest = 0.1), 7.0)
        assertEquals(0.70, pricing.fixedCny!!, 0.0)
    }

    @Test fun fixedFeeNeedsNoTokenSplitButMissingPriceDoesNotPass() {
        val fixed = WanderMeterPricing(price.copy(billingMode = BillingMode.COUNT), 7.2)
        assertEquals(0.072, fixed.amount(null)!!, 1e-12)
        assertEquals(fixed.fixedCny, fixed.amount(usage))
        val missing = WanderMeterPricing(price.copy(inputPricePerMillion = 0.0), 7.2)
        assertFalse(missing.priced)
        assertNull(missing.amount(usage))
    }
}
