package com.ai.assistance.operit.data.stats

import org.json.JSONObject

/**
 * provider 适配层规范化后的 usage 快照（阶段 1 契约 + 诊断标签）。
 *
 * - null 字段表示“未知”（provider 未提供），0 表示 provider 确认该分量为 0
 *   （例如确认无缓存读取/无缓存写入）；任何字段都不得静默把“未知”当作 0；
 *   token 字段使用 [Long] 承载，聚合以 Long 运算避免 Int 溢出，负值一律拒绝为未知。
 * - [completeSnapshot]：本次上报的语义。true = 完整快照（null 字段 = 明确未知，
 *   同一 attempt 合并时覆盖旧值，即“撤销”旧值）；false = 部分更新（null = 字段
 *   省略，保留旧值）。流式增量上报（Anthropic message_start/message_delta、
 *   ToolPkg 新协议 attempt 内的流式更新）是部分更新；最终响应 usage（OpenAI、
 *   Anthropic 非流式、本地实测、ToolPkg 旧协议请求级累计）是完整快照。
 * - [cacheWriteSeparateBilling]：provider 的计费模型是否把“缓存写入”作为独立
 *   计费分量。false = 无独立缓存写入计费概念（OpenAI 兼容系/Gemini/本地/ToolPkg：
 *   缓存写入成本已包含在输入单价内，字段缺失不阻碍费用计算）；true = 缓存写入
 *   独立计费（Anthropic 或 OpenRouter 明确列出的写入），此时该分量未知会导致费用未知。默认 true 保持保守：
 *   未声明时缺失缓存写入字段仍按未知处理。
 * - [reasoningIncludedInOutput]：true = provider 的 output 计数已包含推理 token
 *   （计费时不得再加推理）；false = 推理独立计数；null = provider 未声明，
 *   计费按“已包含”处理以避免重复收费。
 * - [totalInputTokens]：provider 明确上报的**总输入**（含缓存命中/缓存写入）。
 *   当 cached/uncached 拆分未知（如 OpenAI 兼容端点缺 prompt_tokens_details、
 *   Gemini 缺 cachedContentTokenCount）时，总输入仍可表达“至少这么多输入”；
 *   费用只有在 cached/uncached 单价相同（拆分不影响计费）时才可按总输入计算，
 *   否则仍保持未知。拆分已知时，总输入等于普通输入、读取与独立计价写入之和。
 * - [source] 是诊断用的来源标签（哪个解析路径），不含任何凭据或正文。
 */
data class ProviderUsageSnapshot(
    val uncachedInputTokens: Long? = null,
    val cachedInputTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val totalInputTokens: Long? = null,
    val outputTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val reasoningIncludedInOutput: Boolean? = null,
    val cacheWriteSeparateBilling: Boolean = true,
    /** true = 完整快照（null 覆盖旧值）；false = 部分更新（null 保留旧值）。 */
    val completeSnapshot: Boolean = false,
    val source: String,
    // A contradictory cumulative update revokes the prior value. A missing
    // field merely omits an update. These markers stay within this attempt.
    internal val invalidCacheRead: Boolean = false,
    internal val invalidCacheWrite: Boolean = false,
    val toolUsePromptTokens: Long? = null,
    val cacheWriteOneHourTokens: Long? = null,
    // Numeric source fields only. Never turn a derived component into the
    // provider's evidence for the next cumulative fragment.
    internal val suppliedInput: Long? = null,
    internal val suppliedRead: Long? = null,
    internal val suppliedMiss: Long? = null,
    internal val suppliedWrite: Long? = null,
    internal val suppliedTools: Long? = null,
    internal val suppliedThoughts: Long? = null,
    internal val suppliedTotal: Long? = null,
    internal val invalidFields: Boolean = false,
    /** A consistent provider total for which the input/output split is incomplete. */
    val unsplitTotal: Long? = null,
) {
    /** 候选输出可用于展示。单独计费的思考量未返回时，不能断言计费输出等于候选输出。 */
    val billableOutputTokens: Long?
        get() {
            val output = outputTokens ?: return null
            if (reasoningIncludedInOutput != false) return output
            val reasoning = reasoningTokens ?: return null
            return if (Long.MAX_VALUE - output < reasoning) Long.MAX_VALUE else output + reasoning
        }

    /** 是否有任何已知用量分量（含明确 0；完全无已知字段才为 false）。 */
    fun hasKnownFields(): Boolean =
        uncachedInputTokens != null ||
            cachedInputTokens != null ||
            cacheWriteTokens != null ||
            totalInputTokens != null ||
            toolUsePromptTokens != null ||
            outputTokens != null ||
            reasoningTokens != null ||
            unsplitTotal != null
}

/**
 * provider 原始 usage → 阶段 1 契约的归一化（provider 适配层）。
 *
 * 语义事实：
 * - OpenAI 兼容系：`prompt_tokens`/`completion_tokens` 已包含缓存命中与推理 token，
 *   因此 [ProviderUsageSnapshot.cachedInputTokens] 从 `prompt_tokens_details.cached_tokens`
 *   提取、[ProviderUsageSnapshot.uncachedInputTokens] 为差值；`completion_tokens` 包含
 *   推理 → [ProviderUsageSnapshot.reasoningIncludedInOutput] = true。
 * - Anthropic：文档明确 `input_tokens` **不含** `cache_read_input_tokens` 与
 *   `cache_creation_input_tokens`（总量 = 三者之和），因此三个分量各自独立保留，
 *   缓存写入单独计费；`output_tokens` 包含 thinking → 推理已包含在输出。
 * - Gemini：`candidatesTokenCount` 是 response candidates token，`thoughtsTokenCount`
 *   是思考 token（官方 API 独立字段，不含在 candidatesTokenCount 内，按输出计费）
 *   → 计费时输出 = candidates + thoughts。
 * - 本地模型（llama/MNN）：没有 provider usage 对象，token 为本地实测计数
 *   （tokenizer 计数 + 逐 token 生成计数），缓存分量明确为 0。
 *
 * 不保存正文、API key、Cookie 或 endpoint 凭据。
 */
object ProviderUsageNormalizer {

    const val SOURCE_OPENAI_CHAT_COMPLETIONS = "openai_chat_completions"
    const val SOURCE_OPENAI_RESPONSES = "openai_responses"
    const val SOURCE_ANTHROPIC = "anthropic"
    const val SOURCE_GEMINI = "gemini"
    const val SOURCE_LLAMA = "llama_cpp"
    const val SOURCE_MNN = "mnn"
    const val SOURCE_TOOLPKG = "toolpkg_js"

    /** OpenAI chat/completions 系（含 DeepSeek、Kimi、Qwen、Mistral 等兼容端点）。
     *  单次上报即该 attempt 的完整最终 usage → [completeSnapshot] = true。 */
    fun openAiChatCompletions(
        usage: JSONObject?,
        completeSnapshot: Boolean = true,
        providerId: String = "OPENAI",
    ): ProviderUsageSnapshot? {
        return openAiUsage(usage, completeSnapshot, providerId, SOURCE_OPENAI_CHAT_COMPLETIONS)
    }

    /** OpenAI Responses API：`input_tokens_details.cached_tokens` + `output_tokens_details.reasoning_tokens`。
     *  单次上报即完整最终 usage → [completeSnapshot] = true。 */
    fun openAiResponses(
        usage: JSONObject?,
        completeSnapshot: Boolean = true,
        providerId: String = "OPENAI_RESPONSES",
    ): ProviderUsageSnapshot? {
        return openAiUsage(usage, completeSnapshot, providerId, SOURCE_OPENAI_RESPONSES)
    }

    // optLong 会把小数截断、把非法值代成默认数，导致分项冲突也可能被计成命中。
    private fun JSONObject.count(key: String): Long? =
        opt(key)?.toString()?.toLongOrNull()?.takeIf { it >= 0L }

    // Some Responses adapters return Chat-style usage. A pair of conflicting
    // aliases is not a trustworthy total, regardless of its enclosing format.
    private fun JSONObject.aliasCount(first: String, second: String): Long? = when {
        isNull(first) -> count(second)
        isNull(second) -> count(first)
        else -> count(first)?.takeIf { it == count(second) }
    }

    private fun JSONObject.invalidCount(key: String) = !isNull(key) && count(key) == null

    private fun sumCounts(a: Long, b: Long): Long? =
        if (a <= Long.MAX_VALUE - b) a + b else null

    private fun openAiUsage(
        usage: JSONObject?,
        completeSnapshot: Boolean,
        providerId: String,
        source: String,
    ): ProviderUsageSnapshot? {
        usage ?: return null
        val promptDetails = usage.optJSONObject("prompt_tokens_details")
        val inputDetails = usage.optJSONObject("input_tokens_details")
        // Compatible endpoints sometimes return only the DeepSeek pair. An explicit
        // hit can be validated against the total or a matching hit/miss split.
        // A lone miss on an unidentified relay does not establish a cache hit.
        val reported = usage.aliasCount("prompt_tokens", "input_tokens")
        val hasHitMissCounters = providerId == "DEEPSEEK" || providerId == "SILICONFLOW" ||
            (usage.has("prompt_cache_hit_tokens") && (reported != null || usage.has("prompt_cache_miss_tokens")))
        val reads = listOfNotNull(
            promptDetails?.count("cached_tokens"),
            inputDetails?.count("cached_tokens"),
            usage.count("cached_tokens"),
            if (hasHitMissCounters) usage.count("prompt_cache_hit_tokens") else null,
        ).distinct()
        val read = reads.singleOrNull()
        val miss = if (hasHitMissCounters) usage.count("prompt_cache_miss_tokens") else null
        // OpenRouter and DashScope include writes in prompt tokens, but use
        // different detail keys. Other compatible routes retain their pricing.
        val writeKey = when (providerId) {
            "OPENROUTER", "OPENAI", "OPENAI_RESPONSES" -> "cache_write_tokens"
            "ALIYUN" -> "cache_creation_input_tokens"
            else -> null
        }
        val separateWrite = writeKey != null &&
            (promptDetails?.has(writeKey) == true || inputDetails?.has(writeKey) == true)
        val writes = if (separateWrite) {
            listOfNotNull(promptDetails?.count(writeKey), inputDetails?.count(writeKey))
        } else {
            listOfNotNull(
                promptDetails?.count("cache_creation_input_tokens"),
                inputDetails?.count("cache_creation_input_tokens"),
                usage.count("cache_creation_input_tokens"),
            )
        }
        val write = writes.distinct().singleOrNull()
        // Conflicts revoke the split, not independently valid totals or output.
        val malformedHitMiss = hasHitMissCounters &&
            ((usage.has("prompt_cache_hit_tokens") && usage.count("prompt_cache_hit_tokens") == null) ||
                (usage.has("prompt_cache_miss_tokens") && miss == null))
        val invalid = malformedHitMiss || reads.size > 1 ||
            promptDetails?.invalidCount("cached_tokens") == true ||
            inputDetails?.invalidCount("cached_tokens") == true || usage.invalidCount("cached_tokens") ||
            (reported == null && (!usage.isNull("prompt_tokens") || !usage.isNull("input_tokens"))) ||
            (separateWrite && (write == null || promptDetails?.invalidCount(writeKey) == true ||
                inputDetails?.invalidCount(writeKey) == true))
        return ProviderUsageSnapshot(
            suppliedInput = reported, suppliedRead = read, suppliedMiss = miss, suppliedWrite = write,
            invalidFields = invalid,
            outputTokens = usage.aliasCount("completion_tokens", "output_tokens"),
            reasoningTokens = usage.optJSONObject("completion_tokens_details")?.count("reasoning_tokens")
                ?: usage.optJSONObject("output_tokens_details")?.count("reasoning_tokens"),
            reasoningIncludedInOutput = true,
            cacheWriteSeparateBilling = separateWrite,
            completeSnapshot = completeSnapshot,
            source = source,
        ).reconcileChat().takeIf { it.hasKnownFields() || (!completeSnapshot && it.invalidCacheRead) }
    }

    private fun ProviderUsageSnapshot.reconcileChat(): ProviderUsageSnapshot {
        val hit = suppliedRead
        val miss = suppliedMiss
        val write = suppliedWrite
        val splitTotal = if (hit != null && miss != null) sumCounts(hit, miss) else null
        val total = suppliedInput ?: splitTotal.takeUnless { invalidFields }
        val read = hit ?: if (miss != null && total != null && miss <= total) total - miss else null
        val conflict = invalidFields ||
            (hit != null && miss != null && (splitTotal == null || splitTotal != total)) ||
            (total != null && ((read ?: 0L) > total || (miss ?: 0L) > total ||
                (write ?: 0L) > total - (read ?: 0L)))
        val ordinary = when {
            conflict -> null
            total != null && read != null -> total - read - if (cacheWriteSeparateBilling) write ?: 0L else 0L
            !cacheWriteSeparateBilling -> miss
            else -> null
        }
        return copy(
            totalInputTokens = total,
            uncachedInputTokens = ordinary,
            cachedInputTokens = read.takeUnless { conflict },
            cacheWriteTokens = write.takeUnless { conflict },
            invalidCacheRead = conflict && !completeSnapshot,
            invalidCacheWrite = conflict && cacheWriteSeparateBilling && !completeSnapshot,
            // Complete rows never merge fragments; keep equivalent alias shapes equal.
            suppliedInput = suppliedInput.takeUnless { completeSnapshot },
            suppliedRead = suppliedRead.takeUnless { completeSnapshot },
            suppliedMiss = suppliedMiss.takeUnless { completeSnapshot },
            suppliedWrite = suppliedWrite.takeUnless { completeSnapshot },
        )
    }

    /**
     * Anthropic Messages API。`input_tokens` 不含缓存分量（官方文档：总量 =
     * input_tokens + cache_read_input_tokens + cache_creation_input_tokens），
     * 因此 uncached/cached/cacheWrite 直接取各自字段，缓存写入独立计费。
     *
     * 流式 message_start/message_delta 是**部分更新**（[completeSnapshot] = false，
     * 省略字段保留旧值）；非流式最终响应是完整快照（true，null 覆盖旧值）。
     */
    fun anthropic(
        usage: JSONObject?,
        completeSnapshot: Boolean = false,
    ): ProviderUsageSnapshot? {
        usage ?: return null
        val uncached = usage.count("input_tokens")
        val details = usage.optJSONObject("input_tokens_details")
        val reads = listOfNotNull(
            usage.count("cache_read_input_tokens"),
            details?.count("cached_tokens"),
            usage.count("cached_tokens"),
        ).distinct()
        val invalidRead = reads.size > 1 || usage.invalidCount("cache_read_input_tokens") ||
            usage.invalidCount("cached_tokens") || details?.invalidCount("cached_tokens") == true
        val cached = reads.singleOrNull()?.takeUnless { invalidRead }
        // cache_creation_input_tokens 是两档合计，不能与分档重复相加，也不能把其他数值字段算成写入。
        val creation = usage.optJSONObject("cache_creation")
        val shortWrite = creation?.count("ephemeral_5m_input_tokens")
        val longWrite = creation?.count("ephemeral_1h_input_tokens")
        val reportedWrite = usage.count("cache_creation_input_tokens")
        val bothBuckets = shortWrite != null && longWrite != null
        val bucketTotal = if (bothBuckets) sumCounts(shortWrite, longWrite) else null
        val conflictingWrite = reportedWrite != null && (
            (bucketTotal != null && reportedWrite != bucketTotal) ||
                (shortWrite != null && shortWrite > reportedWrite) ||
                (longWrite != null && longWrite > reportedWrite)
            )
        val invalidWrite = usage.invalidCount("cache_creation_input_tokens") ||
            creation?.invalidCount("ephemeral_5m_input_tokens") == true ||
            creation?.invalidCount("ephemeral_1h_input_tokens") == true ||
            (bothBuckets && bucketTotal == null) || conflictingWrite
        val cacheWrite = (reportedWrite ?: bucketTotal).takeUnless { invalidWrite }
        val oneHour = when {
            cacheWrite == null -> null
            longWrite != null -> longWrite
            shortWrite != null -> cacheWrite - shortWrite
            cacheWrite == 0L -> 0L
            else -> null
        }
        val output = usage.count("output_tokens")
        val totalInput = when {
            // 无缓存字段的兼容接口只给出 input_tokens，继续保留原总数，读写拆分未知。
            !usage.has("cache_read_input_tokens") && !usage.has("cache_creation_input_tokens") &&
                !usage.has("cache_creation") && cached == null && !invalidRead -> uncached
            else -> anthropicTotal(uncached, cached, cacheWrite)
        }
        val snapshot =
            ProviderUsageSnapshot(
                uncachedInputTokens = uncached,
                cachedInputTokens = cached,
                cacheWriteTokens = cacheWrite,
                totalInputTokens = totalInput,
                outputTokens = output,
                reasoningTokens = null,
                reasoningIncludedInOutput = true,
                // Anthropic：缓存创建独立计费；字段缺失即该分量未知
                cacheWriteSeparateBilling = true,
                completeSnapshot = completeSnapshot,
                source = SOURCE_ANTHROPIC,
                cacheWriteOneHourTokens = oneHour,
                invalidCacheRead = invalidRead,
                invalidCacheWrite = invalidWrite,
            )
        return snapshot.takeIf { it.hasKnownFields() || (!completeSnapshot && (invalidRead || invalidWrite)) }
    }

    /** Gemini：`usageMetadata`；`candidatesTokenCount` 为 response candidates token，
     *  `thoughtsTokenCount` 为思考 token（官方 API 独立字段，按输出计费，不含在
     *  candidatesTokenCount 内）→ [reasoningIncludedInOutput] = false。
     *  流式逐 chunk 上报的是服务器累计快照，省略字段不代表撤销 → 保持部分更新。 */
    fun gemini(
        usageMetadata: JSONObject?,
        completeSnapshot: Boolean = false,
    ): ProviderUsageSnapshot? {
        usageMetadata ?: return null
        val total = usageMetadata.count("totalTokenCount")
        val result = ProviderUsageSnapshot(
            suppliedInput = usageMetadata.count("promptTokenCount"),
            suppliedRead = usageMetadata.count("cachedContentTokenCount"),
            suppliedTotal = total,
            suppliedTools = usageMetadata.count("toolUsePromptTokenCount"),
            suppliedThoughts = usageMetadata.count("thoughtsTokenCount"),
            outputTokens = usageMetadata.count("candidatesTokenCount"),
            reasoningIncludedInOutput = false,
            cacheWriteSeparateBilling = false,
            completeSnapshot = completeSnapshot,
            source = SOURCE_GEMINI,
            invalidCacheRead = usageMetadata.invalidCount("cachedContentTokenCount"),
            invalidFields = usageMetadata.invalidCount("totalTokenCount") ||
                usageMetadata.invalidCount("promptTokenCount") ||
                usageMetadata.invalidCount("candidatesTokenCount") ||
                usageMetadata.invalidCount("toolUsePromptTokenCount") ||
                usageMetadata.invalidCount("thoughtsTokenCount"),
        ).reconcileGoogle()
        return result.takeIf { it.hasKnownFields() ||
            (!completeSnapshot && (total != null || it.invalidCacheRead || it.invalidFields)) }
    }

    private fun ProviderUsageSnapshot.reconcileGoogle(): ProviderUsageSnapshot {
        // total = prompt (already contains reads) + tool input + candidates + thoughts.
        // Subtract only non-negative known components. Do not infer either
        // unknown from a positive remainder when two components are absent.
        val prompt = suppliedInput
        val total = suppliedTotal
        val read = suppliedRead?.takeIf { prompt == null || it <= prompt }
        var tools = suppliedTools
        var thoughts = suppliedThoughts
        var ambiguous = false
        var conflict = invalidFields && total != null
        if (total != null && prompt != null && outputTokens != null) {
            val rest = total - prompt
            if (rest < outputTokens) {
                conflict = true
            } else {
                val extra = rest - outputTokens
                when {
                    tools != null && tools > extra -> conflict = true
                    thoughts != null && thoughts > extra -> conflict = true
                    tools != null && thoughts != null -> conflict = conflict || extra - tools != thoughts
                    tools != null -> thoughts = extra - tools
                    thoughts != null -> tools = extra - thoughts
                    extra == 0L -> { tools = 0L; thoughts = 0L }
                    else -> ambiguous = true
                }
            }
        } else if (total != null && prompt != null) {
            conflict = conflict || prompt > total || (tools ?: 0L) > total - prompt
            ambiguous = tools == null && total > prompt
        }
        val input = prompt?.takeUnless { conflict || ambiguous }?.let { sumCounts(it, tools ?: 0L) }
        // A cumulative total is useful even when tools and thoughts cannot be
        // separated. Validate all lower bounds, without counting reads twice.
        val unsplit = total?.takeIf { !conflict && (input == null || outputTokens == null || thoughts == null) }
            ?.takeIf { reported ->
                var left = reported
                listOfNotNull(prompt ?: read, tools, outputTokens, thoughts).all { part ->
                    (part <= left).also { fits -> if (fits) left -= part }
                }
            }
        return copy(
            unsplitTotal = unsplit,
            totalInputTokens = input, cachedInputTokens = read,
            uncachedInputTokens = if (read != null && input != null) input - read else null,
            toolUsePromptTokens = tools.takeUnless { conflict },
            reasoningTokens = thoughts.takeUnless { conflict },
            invalidCacheRead = invalidCacheRead || (suppliedRead != null && read == null),
        )
    }

    /** 本地模型（llama.cpp/MNN）：本地实测计数，缓存分量明确为 0；单次完整上报。 */
    fun local(
        uncachedInputTokens: Long,
        outputTokens: Long,
        source: String,
    ): ProviderUsageSnapshot =
        ProviderUsageSnapshot(
            uncachedInputTokens = uncachedInputTokens.coerceAtLeast(0L),
            cachedInputTokens = 0L,
            cacheWriteTokens = 0L,
            totalInputTokens = uncachedInputTokens.coerceAtLeast(0L),
            outputTokens = outputTokens.coerceAtLeast(0L),
            reasoningTokens = null,
            reasoningIncludedInOutput = null,
            cacheWriteSeparateBilling = false,
            completeSnapshot = true,
            source = source,
        )

    /**
     * ToolPkg JS provider：`input` 视为总量（含缓存命中），uncached 为差值。
     * [completeSnapshot] 由协议版本决定：新协议（携带 attempt）为同 attempt 内
     * 的部分更新；旧协议（无 attempt）为整个逻辑请求的累计完整快照。
     * 字段可空（评审 P1-6）：缺省字段 = 未知，绝不继承全局累计计数；跨 attempt
     * 聚合时缺失分量保持未知（不猜测）。Long 语义（评审 P2-1），负值拒绝为未知。
     */
    fun toolPkg(
        input: Long?,
        cachedInput: Long?,
        output: Long?,
        completeSnapshot: Boolean,
    ): ProviderUsageSnapshot {
        val validInput = input?.takeIf { it >= 0 }
        // A partial read can precede the total. Keep it until the same attempt supplies the
        // denominator. A contradictory count must revoke an earlier read, even on its own.
        val read = cachedInput?.takeIf {
            it >= 0 && ((validInput != null && it <= validInput) || (!completeSnapshot && input == null))
        }
        return ProviderUsageSnapshot(
            uncachedInputTokens = if (validInput != null && read != null) validInput - read else null,
            cachedInputTokens = read,
            invalidCacheRead = cachedInput != null && read == null,
            cacheWriteTokens = null,
            totalInputTokens = validInput,
            outputTokens = output?.takeIf { it >= 0 },
            reasoningTokens = null,
            reasoningIncludedInOutput = null,
            cacheWriteSeparateBilling = false,
            completeSnapshot = completeSnapshot,
            source = SOURCE_TOOLPKG,
        )
    }

    private fun anthropicTotal(input: Long?, read: Long?, write: Long?): Long? {
        if (input == null || read == null || write == null) return null
        return sumCounts(input, read)?.let { sumCounts(it, write) }
    }

    /** 仅合并同一次发送的累计分片，避免直接相加或保留上个分片中过期的总量。 */
    fun merge(previous: ProviderUsageSnapshot?, update: ProviderUsageSnapshot): ProviderUsageSnapshot {
        if (previous == null || update.completeSnapshot || previous.source != update.source) return update
        val merged = update.copy(
            uncachedInputTokens = update.uncachedInputTokens ?: previous.uncachedInputTokens,
            cachedInputTokens = update.cachedInputTokens ?: previous.cachedInputTokens.takeUnless { update.invalidCacheRead },
            cacheWriteTokens = update.cacheWriteTokens ?: previous.cacheWriteTokens.takeUnless { update.invalidCacheWrite },
            invalidCacheRead = update.invalidCacheRead || (update.cachedInputTokens == null && previous.invalidCacheRead),
            invalidCacheWrite = update.invalidCacheWrite || (update.cacheWriteTokens == null && previous.invalidCacheWrite),
            totalInputTokens = update.totalInputTokens ?: previous.totalInputTokens,
            outputTokens = update.outputTokens ?: previous.outputTokens,
            reasoningTokens = update.reasoningTokens ?: previous.reasoningTokens,
            toolUsePromptTokens = update.toolUsePromptTokens ?: previous.toolUsePromptTokens,
            cacheWriteOneHourTokens = update.cacheWriteOneHourTokens ?: previous.cacheWriteOneHourTokens
                .takeIf { !update.invalidCacheWrite &&
                    (update.cacheWriteTokens == null || update.cacheWriteTokens == previous.cacheWriteTokens) },
        )
        return when (merged.source) {
            SOURCE_TOOLPKG -> {
                // A legacy request-wide snapshot is never a fragment of an explicit attempt.
                if (previous.completeSnapshot) return update
                val total = merged.totalInputTokens
                val read = merged.cachedInputTokens?.takeIf { total == null || it <= total }
                merged.copy(
                    cachedInputTokens = read,
                    uncachedInputTokens = if (total != null && read != null) total - read else null,
                    invalidCacheRead = merged.invalidCacheRead || (merged.cachedInputTokens != null && read == null),
                )
            }
            SOURCE_ANTHROPIC -> {
                if (merged.cachedInputTokens == null && merged.cacheWriteTokens == null &&
                    !merged.invalidCacheRead && !merged.invalidCacheWrite) return merged
                merged.copy(totalInputTokens = anthropicTotal(
                    merged.uncachedInputTokens, merged.cachedInputTokens, merged.cacheWriteTokens,
                ))
            }
            SOURCE_GEMINI -> merged.copy(
                suppliedInput = update.suppliedInput ?: previous.suppliedInput,
                suppliedRead = update.suppliedRead ?: previous.suppliedRead.takeUnless { update.invalidCacheRead },
                suppliedTotal = update.suppliedTotal ?: previous.suppliedTotal,
                suppliedTools = update.suppliedTools ?: previous.suppliedTools,
                suppliedThoughts = update.suppliedThoughts ?: previous.suppliedThoughts,
                invalidFields = update.invalidFields || (previous.invalidFields && update.suppliedTotal == null),
            ).reconcileGoogle()
            SOURCE_OPENAI_CHAT_COMPLETIONS, SOURCE_OPENAI_RESPONSES -> merged.copy(
                suppliedInput = update.suppliedInput ?: previous.suppliedInput
                    ?: previous.totalInputTokens.takeIf { previous.completeSnapshot },
                suppliedRead = update.suppliedRead ?: previous.suppliedRead
                    ?: previous.cachedInputTokens.takeIf { previous.completeSnapshot },
                suppliedMiss = update.suppliedMiss ?: previous.suppliedMiss,
                suppliedWrite = update.suppliedWrite ?: previous.suppliedWrite
                    ?: previous.cacheWriteTokens.takeIf { previous.completeSnapshot },
                invalidFields = update.invalidFields || (previous.invalidFields && update.suppliedRead == null),
                cacheWriteSeparateBilling = previous.cacheWriteSeparateBilling || update.cacheWriteSeparateBilling,
            ).reconcileChat()
            else -> merged
        }
    }
}
