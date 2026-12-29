package com.ai.assistance.operit.data.stats

/** One successful chat send, including a send following one or more tool results.
 * Display totals can include a local count. Reads/writes require provider evidence. */
internal data class ChatUsageStep(
    val input: Long,
    val output: Long,
    val read: Long?,
    val write: Long?,
    val reportedInput: Boolean,
    val reportedOutput: Boolean,
    val repair: Boolean = false,
    val usageReceived: Boolean = true,
    val toolInput: Long? = null,
    val oneHourWrite: Long? = null,
    /** Exact total, with only observed lower bounds for the missing sides. */
    val unsplitTotal: Long? = null,
)

internal class ChatTurnUsage(val steps: List<ChatUsageStep>, legacyTotals: Pair<Long, Long>? = null) {
    private val inputSum = sum { it.input }
    private val outputSum = sum { it.output }
    private val readSum = sum { it.read ?: 0L }
    private val writeSum = sum { it.write ?: 0L }
    val input = if (steps.isEmpty() && legacyTotals != null) legacyTotals.first else inputSum ?: Long.MAX_VALUE
    val output = if (steps.isEmpty() && legacyTotals != null) legacyTotals.second else outputSum ?: Long.MAX_VALUE
    val reads = readSum ?: Long.MAX_VALUE
    val writes = writeSum ?: Long.MAX_VALUE
    val readReports = steps.count { it.read != null }
    val writeReports = steps.count { it.write != null }
    val exactInput = inputSum != null && steps.isNotEmpty() && steps.all { it.reportedInput }
    val exactOutput = outputSum != null && steps.isNotEmpty() && steps.all { it.reportedOutput }
    val exactReads = readSum != null && steps.isNotEmpty() && readReports == steps.size
    val exactWrites = writeSum != null && steps.isNotEmpty() && writeReports == steps.size
    // Preserve the +442 message/variant, archive and cloud contract. Per-step
    // evidence is separate so an old client never shows a negative lower bound.
    val messageCache = if (exactReads && exactInput && reads <= input) reads else -1L
    val usageReports = steps.count { it.usageReceived }
    val toolInput = sum { it.toolInput ?: 0L }
    // A fraction of the reporting subset is never a whole-turn hit rate.
    val coveredInput = sum { if (it.read != null) it.input else 0L }
        ?.takeIf { total -> total > 0 && steps.all { it.read == null || it.reportedInput } }
    val maxReads: Long? = if (exactInput && readReports in 1 until steps.size) {
        sum { it.read ?: (it.input - (it.toolInput ?: 0L)).coerceAtLeast(0) }
    } else null

    private inline fun sum(value: (ChatUsageStep) -> Long): Long? {
        var total = 0L
        for (step in steps) {
            val part = value(step)
            if (part > Long.MAX_VALUE - total) return null
            total += part
        }
        return total
    }
}

/** One instance belongs to one MessageExecutionContext. A cancelled or stale
 * callback must never finish a different send or overwrite another chat. */
internal class ChatTurnMeter(private val legacyTotals: Pair<Long, Long>? = null) {
    private val completed = mutableListOf<ChatUsageStep>()
    private var current: Request? = null

    @Synchronized
    fun begin(repair: Boolean = false): Request = Request(repair).also { current = it }

    @Synchronized
    fun snapshot(includeActive: Boolean = false): ChatTurnUsage {
        val live = if (includeActive) current?.preview() else null
        return ChatTurnUsage(if (live == null) completed.toList() else completed + live, legacyTotals)
    }

    @Synchronized
    fun appendCompleted(usage: ChatTurnUsage) {
        completed.addAll(usage.steps)
    }

    @Synchronized
    fun seed(input: Long, output: Long, read: Long) {
        current = null
        completed.clear()
        completed.add(ChatUsageStep(input.coerceAtLeast(0), output.coerceAtLeast(0),
            read.takeIf { it in 0..input }, null, true, true))
    }

    inner class Request internal constructor(private val repair: Boolean) {
        private val attempts = mutableMapOf<Int, ProviderUsageSnapshot>()
        private var successful: Int? = null
        private var previewInput = 0L
        private var previewOutput = 0L

        fun update(input: Long, output: Long) = synchronized(this@ChatTurnMeter) {
            previewInput = input.coerceAtLeast(0)
            previewOutput = output.coerceAtLeast(0)
        }

        fun reported(value: ProviderUsageSnapshot, attempt: Int) = synchronized(this@ChatTurnMeter) {
            attempts[attempt] = ProviderUsageNormalizer.merge(attempts[attempt], value)
        }

        fun finalized(attempt: Int?) = synchronized(this@ChatTurnMeter) {
            successful = attempt
        }

        // Never take a cache read from the shared provider counter, which may
        // already belong to a retry or another request using the same model.
        private fun step(input: Long, output: Long): ChatUsageStep {
            val usage = successful?.let(attempts::get)
            val total = usage?.totalInputTokens
            // Local accounting assigns zero *billable* cache components.
            // Neither local tokenizer measures actual KV cache reuse.
            val local = usage?.source == ProviderUsageNormalizer.SOURCE_LLAMA ||
                usage?.source == ProviderUsageNormalizer.SOURCE_MNN
            val read = usage?.cachedInputTokens?.takeIf { !local && it >= 0 && (total == null || it <= total) }
            val generated = usage?.billableOutputTokens ?: usage?.outputTokens
            val unsplit = usage?.unsplitTotal
            return ChatUsageStep(
                input = total ?: if (unsplit != null) {
                    (usage.suppliedInput ?: read ?: 0L) + (usage.toolUsePromptTokens ?: 0L)
                } else input.coerceAtLeast(read ?: 0L),
                output = if (unsplit != null) {
                    (usage.outputTokens ?: 0L) + (usage.reasoningTokens ?: 0L)
                } else generated ?: output.coerceAtLeast(0),
                read = read,
                write = usage?.cacheWriteTokens?.takeIf { !local && it >= 0 },
                reportedInput = total != null && (usage.source != ProviderUsageNormalizer.SOURCE_ANTHROPIC ||
                    (read != null && usage.cacheWriteTokens != null)),
                reportedOutput = usage?.billableOutputTokens != null,
                repair = repair,
                usageReceived = usage?.hasKnownFields() == true,
                toolInput = usage?.toolUsePromptTokens,
                oneHourWrite = usage?.cacheWriteOneHourTokens,
                unsplitTotal = unsplit,
            )
        }

        internal fun preview(): ChatUsageStep = step(previewInput, previewOutput)

        fun discard() = synchronized(this@ChatTurnMeter) {
            if (this === current) current = null
        }

        fun finish(input: Long, output: Long) = synchronized(this@ChatTurnMeter) {
            if (this === current) {
                completed.add(step(input, output))
                current = null
            }
        }
    }
}
