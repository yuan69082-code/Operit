package com.ai.assistance.operit.ui.features.chat.components

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * 计算缓存命中率：缓存输入 / 输入，保留两位小数并向下截断（不做四舍五入）。
 * 例如 99.999% 显示为 99.99%，不会进位到 100.00%。
 * 输入为 0 时命中率无意义，返回 "-"。
 */
internal fun formatCacheHitRate(cachedInput: Long, input: Long, upperBound: Boolean = false): String {
    if (input <= 0L || cachedInput !in 0L..input) return "-"
    return BigDecimal.valueOf(cachedInput).movePointRight(2)
        .divide(BigDecimal.valueOf(input), 2, if (upperBound) RoundingMode.UP else RoundingMode.DOWN)
        .toPlainString() + "%"
}
