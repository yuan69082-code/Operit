package com.ai.assistance.operit.ui.features.tokenstats

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.stats.TokenStatsCostSummary
import com.ai.assistance.operit.data.stats.TokenStatsDisplayUnit
import com.ai.assistance.operit.data.stats.TokenStatsTokenAggregate
import com.ai.assistance.operit.data.stats.TokenStatsTotals
import com.ai.assistance.operit.data.stats.formatTokenCount
import java.util.Locale

// SQL 的 SUM 在全缺失时也是 0。保留已知小计并标注，只有完整的零才显示为 0。
internal fun TokenStatsTokenAggregate.displayTokens(unit: TokenStatsDisplayUnit): String =
    when {
        isFullyKnown -> formatTokenCount(knownSum, unit)
        knownSum > 0L -> "${formatTokenCount(knownSum, unit)}*"
        else -> "–"
    }

internal val TokenStatsTokenAggregate.exactValue: Double?
    get() = if (isFullyKnown) knownSum.toDouble() else null

internal fun TokenStatsCostSummary.displayEstimate(
    currency: PricingCurrency,
    compact: Boolean = false,
): String {
    val partial = unknownContributionCount > 0L
    if (partial && knownAmount == 0.0) return "–"
    val amount = formatMoney(knownAmount, currency, compact)
    val estimate = if (amount.startsWith("<")) amount else "≈$amount"
    return if (partial) "$estimate*" else estimate
}

internal fun formatMoney(amount: Double, currency: PricingCurrency, compact: Boolean = false): String {
    val precision = if (compact && (amount == 0.0 || amount >= 0.005)) "%.2f" else "%.4f"
    if (amount > 0.0 && amount < 0.00005) return "<${currency.symbol}0.0001"
    return "${currency.symbol}${String.format(Locale.US, precision, amount)}"
}

// 不能用缺失项拼出总量，也不能把重叠的旧记录画成超过总量的堆叠柱。
internal val TokenStatsTotals.hasCompleteBreakdown: Boolean
    get() {
        if (!uncachedInput.isFullyKnown || !cachedInput.isFullyKnown || !cacheWrite.isFullyKnown ||
            !totalInput.isFullyKnown || !output.isFullyKnown || !totalTokens.isFullyKnown
        ) return false
        val input = totalInput.knownSum
        return input in 0L..totalTokens.knownSum &&
            totalTokens.knownSum - input == output.knownSum &&
            uncachedInput.knownSum in 0L..input &&
            cachedInput.knownSum in 0L..(input - uncachedInput.knownSum) &&
            input - uncachedInput.knownSum - cachedInput.knownSum == cacheWrite.knownSum
    }

// 分项覆盖计数可能属于同一个请求，不推导缺失请求数。
internal val TokenStatsTotals.hasMissingData: Boolean
    get() = !hasCompleteBreakdown || cost.unknownContributionCount > 0L

internal fun TokenStatsTotals.compositionShare(part: TokenStatsTokenAggregate): Double? {
    if (!hasCompleteBreakdown || totalTokens.knownSum <= 0L) return null
    return part.knownSum.toDouble() / totalTokens.knownSum
}
