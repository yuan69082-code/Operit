package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.TokenCacheManager

/** One instance per HTTP attempt. A later stream fragment may only report output. */
internal class ProviderTokenCounters {
    private var previous: ProviderUsageSnapshot? = null
    private var estimatedInput = 0L

    fun update(manager: TokenCacheManager, usage: ProviderUsageSnapshot, overwriteOutput: Boolean = true) {
        if (previous == null) estimatedInput = manager.totalInputTokenCount
        val current = ProviderUsageNormalizer.merge(previous, usage)
        previous = current
        val read = current.cachedInputTokens
        val total = current.totalInputTokens
        val prompt = current.suppliedInput.takeIf { current.unsplitTotal != null }
        if (total != null || prompt != null || read != null || manager.cachedInputTokenCount >= 0) {
            // Claude may report reads without a write count. The live context
            // estimate must accommodate the observed components, but is never
            // sent to the ledger or used to infer a missing cache count.
            val context = total ?: prompt ?: maxOf(estimatedInput, observedInput(current))
            manager.updateActualTokens(context - (read ?: 0L), read ?: -1L)
        }
        if (overwriteOutput) {
            // Gemini can report candidates without thoughts. Preserve the observed
            // candidate count on screen while the billed amount stays unknown.
            (current.billableOutputTokens ?: current.outputTokens)?.let(manager::setOutputTokens)
        }
    }

    private fun observedInput(usage: ProviderUsageSnapshot): Long = listOfNotNull(
        usage.uncachedInputTokens, usage.cachedInputTokens,
        usage.cacheWriteTokens.takeIf { usage.cacheWriteSeparateBilling },
    ).fold(0L) { sum, count -> sum + minOf(Long.MAX_VALUE - sum, count) }
}
