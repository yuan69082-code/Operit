package com.ai.assistance.operit.data.stats

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import com.ai.assistance.operit.data.model.BillingMode

data class CacheWriteSplit(val oneHourTokens: Long, val complete: Boolean)

object TokenCostCalculator {
    fun saturatedAdd(left: Long, right: Long): Long =
        if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    fun currentCost(
        row: TokenUsageModelAggregateRow,
        pricing: ResolvedTokenPricing,
        targetCurrency: PricingCurrency,
        usdToCnyRate: Double,
        writeTimes: CacheWriteSplit? = null,
    ): TokenStatsCostSummary {
        val amounts = mutableMapOf<PricingCurrency, Double>()
        fun include(unit: PricingCurrency, amount: Double) {
            if (amount > 0.0) amounts[unit] = (amounts[unit] ?: 0.0) + amount
        }
        val unknown: Long
        if (pricing.billingMode == BillingMode.COUNT) {
            include(pricing.requestCurrency, pricing.pricePerRequest * row.requests)
            unknown =
                if (pricing.pricePerRequest > 0.0 || pricing.explicitZeroPrice) {
                    0L
                } else {
                    row.requests
                }
        } else {
            var unknownRequests = 0L
            fun add(tokens: Long, known: Long, price: Double, missing: Boolean, unit: PricingCurrency) {
                if (price <= 0.0 && missing && (tokens > 0 || known < row.requests)) {
                    unknownRequests = row.requests
                } else if (price > 0.0) {
                    include(unit, tokens.toDouble() * price / 1_000_000.0)
                    unknownRequests = maxOf(unknownRequests, row.requests - known)
                }
            }
            if (
                pricing.inputCurrency == pricing.readCurrency && pricing.inputCurrency == pricing.writeCurrency &&
                pricing.inputPricePerMillion == pricing.cachedInputPricePerMillion &&
                pricing.inputPricePerMillion == pricing.cacheWritePricePerMillion
            ) {
                add(row.totalInputTokens, row.totalInputKnown, pricing.inputPricePerMillion,
                    pricing.inputRateMissing || pricing.readRateMissing || pricing.writeRateMissing, pricing.writeCurrency)
            } else {
                add(row.uncachedInputTokens, row.uncachedInputKnown, pricing.inputPricePerMillion, pricing.inputRateMissing, pricing.inputCurrency)
                add(row.cachedInputTokens, row.cachedInputKnown, pricing.cachedInputPricePerMillion, pricing.readRateMissing, pricing.readCurrency)
                add(row.cacheWriteTokens, row.cacheWriteKnown, pricing.cacheWritePricePerMillion, pricing.writeRateMissing, pricing.writeCurrency)
                if (writeTimes != null && row.providerModel == CacheWriteTimes.MODEL &&
                    pricing.usesDefaultWriteRate && row.cacheWriteTokens > 0L) {
                    // The built-in write rate already includes the 5-minute
                    // charge. Add just the 1-hour difference, once.
                    if (writeTimes.oneHourTokens in 0..row.cacheWriteTokens) {
                        include(pricing.writeCurrency, writeTimes.oneHourTokens.toDouble() *
                            (2 * pricing.inputPricePerMillion - pricing.cacheWritePricePerMillion) / 1_000_000.0)
                        if (!writeTimes.complete) unknownRequests = maxOf(unknownRequests, 1L)
                    } else unknownRequests = row.requests
                }
            }
            add(row.outputTokens, row.outputKnown, pricing.outputPricePerMillion, pricing.outputRateMissing, pricing.outputCurrency)
            unknown =
                if (
                    !pricing.explicitZeroPrice && pricing.inputPricePerMillion <= 0.0 &&
                    pricing.cachedInputPricePerMillion <= 0.0 &&
                    pricing.cacheWritePricePerMillion <= 0.0 &&
                    pricing.outputPricePerMillion <= 0.0
                ) {
                    row.requests
                } else {
                    unknownRequests
                }
        }
        val converted = amounts.entries.sumOf { (unit, amount) ->
            TokenCostCurrency.convertTo(amount, unit, targetCurrency, usdToCnyRate)
        }
        return TokenStatsCostSummary(
            currency = targetCurrency,
            knownAmount = converted,
            unknownContributionCount = unknown,
            totalContributionCount = row.requests,
            rateUsed = usdToCnyRate,
            originalCurrencyAmounts = amounts,
        )
    }
}

object TokenCostCurrency {
    const val DEFAULT_USD_TO_CNY_RATE = 7.0

    fun convertTo(
        amount: Double,
        source: PricingCurrency,
        target: PricingCurrency,
        usdToCnyRate: Double,
    ): Double = when {
        source == target -> amount
        source == PricingCurrency.USD -> amount * usdToCnyRate
        else -> amount / usdToCnyRate
    }
}
