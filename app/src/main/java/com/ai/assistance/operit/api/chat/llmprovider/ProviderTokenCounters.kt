package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.TokenCacheManager

/** One instance per HTTP attempt. A later stream fragment may only report output. */
internal class ProviderTokenCounters {
    private var previous: ProviderUsageSnapshot? = null

    fun update(manager: TokenCacheManager, usage: ProviderUsageSnapshot, overwriteOutput: Boolean = true) {
        val current = ProviderUsageNormalizer.merge(previous, usage)
        previous = current
        current.totalInputTokens?.let { total ->
            val read = current.cachedInputTokens
            // All input, including cache writes, still occupies context. Only reads
            // are subtracted here because TokenCacheManager adds those back itself.
            manager.updateActualTokens(total - (read ?: 0L), read ?: -1L)
        }
        if (overwriteOutput) {
            // Gemini can report candidates without thoughts. Preserve the observed
            // candidate count on screen while the billed amount stays unknown.
            (current.billableOutputTokens ?: current.outputTokens)?.let(manager::setOutputTokens)
        }
    }
}
