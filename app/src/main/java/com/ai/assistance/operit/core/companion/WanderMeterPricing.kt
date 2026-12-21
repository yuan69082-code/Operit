package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.data.model.BillingMode
import com.ai.assistance.operit.data.model.TokenUsageRecordEntity
import com.ai.assistance.operit.data.stats.ResolvedTokenPricing
import com.ai.assistance.operit.data.stats.TokenCostCalculator
import java.math.BigDecimal

/** Use exactly the successful attempt accepted by TokenTrackingAIService. A
 * provider's missing split must remain unknown whenever cache prices differ. */
internal class WanderMeterPricing(private val price: ResolvedTokenPricing, private val rate: Double) {
    val priced = when (price.billingMode) {
        BillingMode.COUNT -> price.pricePerRequest > 0.0
        BillingMode.TOKEN -> price.inputPricePerMillion > 0.0 && price.outputPricePerMillion > 0.0
    }

    val fixedCny = when {
        !priced || price.billingMode != BillingMode.COUNT -> null
        price.currency == PricingCurrency.USD -> BigDecimal.valueOf(price.pricePerRequest)
            .multiply(BigDecimal.valueOf(rate)).toDouble()
        else -> price.pricePerRequest
    }

    fun description(): String = with(price) {
        val tariff = if (billingMode == BillingMode.COUNT) "$pricePerRequest ${currency.code}/次"
        else "每百万 Token 单价（${currency.code}）输入 $inputPricePerMillion、缓存命中 $cachedInputPricePerMillion、" +
            "缓存写入 $cacheWritePricePerMillion、输出 $outputPricePerMillion"
        if (currency == PricingCurrency.USD) "$tariff · 美元汇率 $rate" else tariff
    }

    fun amount(record: TokenUsageRecordEntity?): Double? {
        if (fixedCny != null) return fixedCny
        if (!priced || record == null) return null
        fun known(value: Long?) = if (value == null) 0L else 1L
        val row = with(record) {
            TokenUsageModelAggregateRow(
                provider, model, configId, requestCount,
                uncachedInputTokens ?: 0L, known(uncachedInputTokens),
                cachedInputTokens ?: 0L, known(cachedInputTokens),
                cacheWriteTokens ?: 0L, known(cacheWriteTokens),
                totalInputTokens ?: 0L, known(totalInputTokens),
                outputTokens ?: 0L, known(outputTokens)
            )
        }
        val cost = TokenCostCalculator.currentCost(row, price, PricingCurrency.CNY, rate)
        return cost.knownAmount.takeIf { cost.unknownContributionCount == 0L && it.isFinite() }
    }
}
