package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.tools.packTool.TOOLPKG_EVENT_AI_PROVIDER_CALCULATE_INPUT_TOKENS
import com.ai.assistance.operit.core.tools.packTool.TOOLPKG_EVENT_AI_PROVIDER_LIST_MODELS
import com.ai.assistance.operit.core.tools.packTool.TOOLPKG_EVENT_AI_PROVIDER_SEND_MESSAGE
import com.ai.assistance.operit.core.tools.packTool.TOOLPKG_EVENT_AI_PROVIDER_TEST_CONNECTION
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ModelOption
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.plugins.toolpkg.ToolPkgAiProviderRegistration
import com.ai.assistance.operit.plugins.toolpkg.decodeToolPkgHookResult
import com.ai.assistance.operit.plugins.toolpkg.jsonObjectToMap
import com.ai.assistance.operit.plugins.toolpkg.toolPkgPackageManager
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.stream.Stream
import java.util.UUID
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class ToolPkgJsAiProviderService(
    private val config: ModelConfigData,
    private val provider: ToolPkgAiProviderRegistration
) : AIService {
    internal sealed interface ProviderHookValue {
        data object NullValue : ProviderHookValue

        data class TextValue(
            val value: String
        ) : ProviderHookValue

        data class BooleanValue(
            val value: Boolean
        ) : ProviderHookValue

        data class NumberValue(
            val value: Number
        ) : ProviderHookValue

        data class ObjectValue(
            val value: JSONObject
        ) : ProviderHookValue

        data class ArrayValue(
            val value: JSONArray
        ) : ProviderHookValue
    }

    // Only the display snapshot is shared. The attempt map belongs to a single stream.
    @Volatile
    private var currentUsage: ProviderUsageSnapshot? = null

    private val ProviderUsageSnapshot?.displayRead: Long
        get() = if (this?.totalInputTokens == null) -1L else cachedInputTokens ?: -1L

    private val executionChatId =
        "toolpkg-ai-provider:${provider.providerId}:${UUID.randomUUID().toString().replace("-", "")}"

    private val providerRuntimeContextKey =
        "toolpkg_provider:${provider.containerPackageName}:${provider.providerId.trim().lowercase()}"

    override val inputTokenCount: Long
        get() = currentUsage?.totalInputTokens ?: 0L

    override val cachedInputTokenCount: Long
        get() = currentUsage.displayRead

    override val outputTokenCount: Long
        get() = currentUsage?.outputTokens ?: 0L

    override val providerModel: String
        get() = "${provider.displayName}:${config.modelName}"

    override fun resetTokenCounts() {
        currentUsage = null
    }

    override fun cancelStreaming() {
        toolPkgPackageManager().cancelToolPkgExecutionsForChat(executionChatId)
    }

    /**
     * 测试缝：替换真实包管理器 hook 调用，使 sendMessage 的真实 hook 编排层
     * （intermediate channel、解码、usage 提取、chunk 发射、attempt 语义）
     * 可在 JVM 测试中验证；生产为 null（走真实 [PackageManager]）。
     */
    internal var mainHookRunnerOverride: ToolPkgMainHookRunner? = null

    override suspend fun getModelsList(context: Context): Result<List<ModelOption>> {
        return runCatching {
            val decoded =
                invokeProviderFunction(
                    functionName = provider.listModelsFunctionName,
                    functionSource = provider.listModelsFunctionSource,
                    event = TOOLPKG_EVENT_AI_PROVIDER_LIST_MODELS,
                    eventPayload = buildBasePayload(context)
                )
            ensureNoFatalError(decoded)
            parseModelOptions(decoded)
        }
    }

    override suspend fun sendMessage(
        context: Context,
        chatHistory: List<PromptTurn>,
        modelParameters: List<ModelParameter<*>>,
        enableThinking: Boolean,
        stream: Boolean,
        availableTools: List<ToolPrompt>?,
        preserveThinkInHistory: Boolean,
        onTokensUpdated: suspend (input: Long, cachedInput: Long, output: Long) -> Unit,
        onUsageReported: (suspend (ProviderUsageSnapshot, attempt: Int) -> Unit)?,
        onNonFatalError: suspend (error: String) -> Unit,
        enableRetry: Boolean,
        recordTokenUsage: Boolean,
        onUsageFinalized: (suspend (attempt: Int?) -> Unit)?,
    ): Stream<String> = com.ai.assistance.operit.util.stream.stream {
        var hasIntermediateTextChunk = false
        resetTokenCounts()
        val attempts = mutableMapOf<Int, ProviderUsageSnapshot>()
        var displayed: ProviderUsageSnapshot? = null

        suspend fun display(value: ProviderUsageSnapshot?) {
            displayed = value
            currentUsage = value
            onTokensUpdated(value?.totalInputTokens ?: 0L, value.displayRead, value?.outputTokens ?: 0L)
        }

        suspend fun report(frame: ProviderHookValue): TokenUsage? {
            val usage = extractUsage(frame) ?: return null
            val snapshot = ProviderUsageNormalizer.toolPkg(
                input = usage.input,
                cachedInput = usage.cachedInput,
                output = usage.output,
                completeSnapshot = !usage.attemptPresent
            )
            val update = if (usage.invalidRead) snapshot.copy(invalidCacheRead = true) else snapshot
            val merged = ProviderUsageNormalizer.merge(attempts[usage.attempt], update)
            attempts[usage.attempt] = merged
            display(merged)
            onUsageReported?.invoke(update, usage.attempt)
            return usage
        }

        val decoded =
            invokeProviderFunction(
                functionName = provider.sendMessageFunctionName,
                functionSource = provider.sendMessageFunctionSource,
                event = TOOLPKG_EVENT_AI_PROVIDER_SEND_MESSAGE,
                eventPayload =
                    buildBasePayload(context).apply {
                        put("chatHistory", JSONArray(chatHistory.map(::serializePromptTurn)))
                        put("modelParameters", JSONArray(modelParameters.map(::serializeModelParameter)))
                        put(
                            "availableTools",
                            availableTools?.let { tools -> JSONArray(tools.map(::serializeToolPrompt)) }
                        )
                        put("enableThinking", enableThinking)
                        put("stream", stream)
                        put("preserveThinkInHistory", preserveThinkInHistory)
                        put("enableRetry", enableRetry)
                    },
                onIntermediateResult = { intermediateDecoded ->
                    report(intermediateDecoded)
                    extractNonFatalError(intermediateDecoded)?.let { error ->
                        onNonFatalError(error)
                    }
                    extractMessageChunks(intermediateDecoded).forEach { chunk ->
                        hasIntermediateTextChunk = true
                        emit(chunk)
                    }
                }
            )

        // 最终结果的 usage 必须和明确的成功完成信号属于同一个 attempt。
        val finalUsage = report(decoded)
        ensureNoFatalError(decoded)
        extractNonFatalError(decoded)?.let { error ->
            onNonFatalError(error)
        }
        if (!hasIntermediateTextChunk) {
            extractMessageChunks(decoded).forEach { chunk ->
                emit(chunk)
            }
        }
        val finalJson = (decoded as? ProviderHookValue.ObjectValue)?.value
        val finalAttempt = when {
            finalUsage != null -> finalUsage.attempt
            finalJson != null && finalJson.hasAttempt() -> finalJson.attemptNumber()
                ?.takeUnless { attempts[it]?.completeSnapshot == true }
            attempts.size == 1 && attempts[1]?.completeSnapshot == true -> 1
            else -> null
        }
        // A final frame can select an earlier attempt or a retry with no reported usage.
        val selected = finalAttempt?.let(attempts::get)
        if (displayed !== selected) display(selected)
        onUsageFinalized?.invoke(finalAttempt)
    }

    override suspend fun testConnection(context: Context): Result<String> {
        val decoded =
            try {
                invokeProviderFunction(
                    functionName = provider.testConnectionFunctionName,
                    functionSource = provider.testConnectionFunctionSource,
                    event = TOOLPKG_EVENT_AI_PROVIDER_TEST_CONNECTION,
                    eventPayload = buildBasePayload(context),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            }
        return runCatching {
            ensureNoFatalError(decoded)
            parseConnectionMessage(decoded)
        }
    }

    override suspend fun calculateInputTokens(
        chatHistory: List<PromptTurn>,
        availableTools: List<ToolPrompt>?
    ): Long {
        val decoded =
            invokeProviderFunction(
                functionName = provider.calculateInputTokensFunctionName,
                functionSource = provider.calculateInputTokensFunctionSource,
                event = TOOLPKG_EVENT_AI_PROVIDER_CALCULATE_INPUT_TOKENS,
                eventPayload =
                    buildBasePayload(context = null).apply {
                        put("chatHistory", JSONArray(chatHistory.map(::serializePromptTurn)))
                        put(
                            "availableTools",
                            availableTools?.let { tools -> JSONArray(tools.map(::serializeToolPrompt)) }
                        )
                    }
            )
        ensureNoFatalError(decoded)
        return parseTokenCount(decoded)
    }

    override fun release() {
        cancelStreaming()
    }

    private suspend fun invokeProviderFunction(
        functionName: String,
        functionSource: String?,
        event: String,
        eventPayload: JSONObject,
        onIntermediateResult: (suspend (ProviderHookValue) -> Unit)? = null
    ): ProviderHookValue = coroutineScope {
        val intermediateChannel =
            if (onIntermediateResult == null) {
                null
            } else {
                Channel<Any?>(capacity = Channel.UNLIMITED)
            }
        val intermediateJob =
            intermediateChannel?.let { channel ->
                launch(Dispatchers.IO) {
                    for (raw in channel) {
                        onIntermediateResult?.invoke(
                            decodeProviderHookValue(decodeToolPkgHookResult(raw))
                        )
                    }
                }
            }

        try {
            val result =
                withContext(Dispatchers.IO) {
                    val override = mainHookRunnerOverride
                    if (override != null) {
                        override.run(
                            containerPackageName = provider.containerPackageName,
                            functionName = functionName,
                            event = event,
                            pluginId = "${provider.providerId}:$event",
                            inlineFunctionSource = functionSource,
                            eventPayload =
                                jsonObjectToMap(
                                    JSONObject(eventPayload.toString()).put("chatId", executionChatId)
                                ),
                            executionContextKey = providerRuntimeContextKey,
                            runtimeKind = "provider",
                            onIntermediateResult =
                                intermediateChannel?.let { channel ->
                                    { raw ->
                                        channel.trySend(raw)
                                    }
                                }
                        )
                    } else {
                        val manager = toolPkgPackageManager()
                        manager.runToolPkgMainHook(
                            containerPackageName = provider.containerPackageName,
                            functionName = functionName,
                            event = event,
                            pluginId = "${provider.providerId}:$event",
                            inlineFunctionSource = functionSource,
                            eventPayload =
                                jsonObjectToMap(
                                    JSONObject(eventPayload.toString()).put("chatId", executionChatId)
                                ),
                            executionContextKey = providerRuntimeContextKey,
                            runtimeKind = "provider",
                            dispatchIntermediateOnMain = false,
                            onIntermediateResult =
                                intermediateChannel?.let { channel ->
                                    { raw ->
                                        channel.trySend(raw)
                                    }
                                }
                        )
                    }
                }
            decodeProviderHookValue(
                result.getOrElse { error -> throw error }?.let { raw -> decodeToolPkgHookResult(raw) }
            )
        } finally {
            intermediateChannel?.close()
            intermediateJob?.join()
        }
    }

    private fun buildBasePayload(context: Context?): JSONObject {
        return jsonObjectOf(
            "providerId" to provider.providerId,
            "providerDisplayName" to provider.displayName,
            "providerDescription" to provider.description,
            "config" to serializeModelConfig(context)
        )
    }

    private fun serializeModelConfig(context: Context?): JSONObject {
        return jsonObjectOf(
            "id" to config.id,
            "name" to config.name,
            "apiProviderType" to config.apiProviderTypeId,
            "apiProviderTypeId" to config.apiProviderTypeId,
            "apiKey" to config.apiKey,
            "apiEndpoint" to config.apiEndpoint,
            "modelName" to config.modelName,
            "customHeaders" to decodeJsonObjectString(config.customHeaders),
            "customParameters" to decodeJsonArrayString(config.customParameters),
            "enableDirectImageProcessing" to config.enableDirectImageProcessing,
            "enableDirectAudioProcessing" to config.enableDirectAudioProcessing,
            "enableDirectVideoProcessing" to config.enableDirectVideoProcessing,
            "enableGoogleSearch" to config.enableGoogleSearch,
            "enableClaude1hPromptCache" to config.enableClaude1hPromptCache,
            "enableToolCall" to config.enableToolCall,
            "requestLimitPerMinute" to config.requestLimitPerMinute,
            "maxConcurrentRequests" to config.maxConcurrentRequests,
            "locale" to context?.resources?.configuration?.locales?.get(0)?.toLanguageTag()
        )
    }

    private fun serializePromptTurn(turn: PromptTurn): JSONObject {
        return jsonObjectOf(
            "kind" to turn.kind.name,
            "content" to ChatUtils.stripOpenAiResponsesProtocolMarkup(turn.content),
            "toolName" to turn.toolName,
            "metadata" to turn.metadata
        )
    }

    private fun serializeModelParameter(parameter: ModelParameter<*>): JSONObject {
        return jsonObjectOf(
            "id" to parameter.id,
            "name" to parameter.name,
            "value" to parameter.currentValue,
            "type" to parameter.valueType.name,
            "category" to parameter.category.name,
            "enabled" to parameter.isEnabled,
            "custom" to parameter.isCustom
        )
    }

    private fun serializeToolPrompt(tool: ToolPrompt): JSONObject {
        return jsonObjectOf(
            "name" to tool.name,
            "description" to tool.description,
            "parameters" to tool.parameters,
            "parametersStructured" to
                JSONArray(
                    tool.parametersStructured?.map { schema ->
                        jsonObjectOf(
                            "name" to schema.name,
                            "type" to schema.type,
                            "description" to schema.description,
                            "required" to schema.required,
                            "default" to schema.default
                        )
                    } ?: emptyList<JSONObject>()
                )
        )
    }

    private fun decodeJsonObjectString(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "{}") {
            return JSONObject()
        }
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun decodeJsonArrayString(raw: String): JSONArray {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "[]") {
            return JSONArray()
        }
        return try {
            JSONArray(trimmed)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun parseModelOptions(decoded: ProviderHookValue): List<ModelOption> {
        val items =
            when (decoded) {
                is ProviderHookValue.ObjectValue ->
                    decodeProviderHookValue(
                        if (decoded.value.has("models")) decoded.value.opt("models") else decoded.value
                    )
                is ProviderHookValue.ArrayValue -> decoded
                else -> decoded
            }
        return when (items) {
            is ProviderHookValue.ArrayValue ->
                (0 until items.value.length()).mapNotNull { index ->
                    parseModelOption(decodeProviderHookValue(items.value.opt(index)))
                }
            else -> listOfNotNull(parseModelOption(items))
        }
    }

    private fun parseModelOption(raw: ProviderHookValue): ModelOption? {
        return when (raw) {
            ProviderHookValue.NullValue -> null
            is ProviderHookValue.TextValue ->
                raw.value.trim().takeIf { it.isNotBlank() }?.let { ModelOption(id = it, name = it) }
            is ProviderHookValue.ObjectValue -> {
                val id =
                    raw.value.optString("id")
                        .ifBlank { raw.value.optString("name") }
                        .ifBlank { raw.value.optString("model") }
                        .trim()
                val name =
                    raw.value.optString("name")
                        .ifBlank { raw.value.optString("displayName") }
                        .ifBlank { raw.value.optString("title") }
                        .ifBlank { id }
                        .trim()
                if (id.isBlank()) null else ModelOption(id = id, name = name)
            }
            else -> null
        }
    }

    private fun parseConnectionMessage(decoded: ProviderHookValue): String {
        return when (decoded) {
            is ProviderHookValue.TextValue -> decoded.value.ifBlank { "Connection successful" }
            is ProviderHookValue.BooleanValue ->
                if (decoded.value) "Connection successful" else error("Connection failed")
            is ProviderHookValue.ObjectValue -> {
                val success =
                    if (decoded.value.has("success")) {
                        decoded.value.optBoolean("success", true)
                    } else {
                        true
                    }
                if (!success) {
                    throw IllegalStateException(
                        decoded.value.optString("error").ifBlank { "Connection failed" }
                    )
                }
                decoded.value.optString("message").ifBlank { "Connection successful" }
            }
            else -> "Connection successful"
        }
    }

    private fun parseTokenCount(decoded: ProviderHookValue): Long {
        return when (decoded) {
            is ProviderHookValue.NumberValue -> decoded.value.toTokenCountLong()
            is ProviderHookValue.TextValue ->
                decoded.value.trim().toBigDecimalOrNull()?.toTokenCountLong()
                    ?: throw IllegalStateException("Invalid token count result: ${decoded.value}")
            is ProviderHookValue.ObjectValue -> {
                decoded.value.optTokenCount("tokens", "inputTokens", "count")
                    ?: throw IllegalStateException("Invalid token count result")
            }
            else -> throw IllegalStateException("Invalid token count result")
        }
    }

    private fun Number.toTokenCountLong(): Long {
        return toString().toBigDecimal().toTokenCountLong()
    }

    private fun java.math.BigDecimal.toTokenCountLong(): Long {
        return longValueExact().coerceAtLeast(0L)
    }

    private fun JSONObject.optTokenCount(vararg keys: String): Long? {
        for (key in keys) {
            if (!has(key) || isNull(key)) continue
            val parsed = when (val raw = opt(key)) {
                is Number -> raw.toTokenCountLong()
                is String -> raw.trim().toBigDecimalOrNull()?.toTokenCountLong()
                else -> null
            }
            if (parsed != null) return parsed
        }
        return null
    }

    /**
     * 账本路径的 Long 读取（评审 P2-1）：全程 Long，绝不 Int 截断/回绕；
     * 负值拒绝为未知（null）。
     */
    private fun JSONObject.optTokenCountLong(vararg keys: String): Long? {
        var count: Long? = null
        for (key in keys) {
            if (!has(key) || isNull(key)) continue
            val number = opt(key).toString().trim().toBigDecimalOrNull() ?: return null
            val parsed = try {
                number.longValueExact()
            } catch (_: ArithmeticException) {
                return null
            }
            if (parsed < 0 || (count != null && count != parsed)) return null
            count = parsed
        }
        return count
    }

    private fun ensureNoFatalError(decoded: ProviderHookValue) {
        when (decoded) {
            is ProviderHookValue.ObjectValue -> {
                val success =
                    if (decoded.value.has("success")) {
                        decoded.value.optBoolean("success", true)
                    } else {
                        true
                    }
                if (!success) {
                    throw IllegalStateException(
                        decoded.value.optString("error").ifBlank { "ToolPkg AI provider call failed" }
                    )
                }
            }
            else -> Unit
        }
    }

    private fun extractNonFatalError(decoded: ProviderHookValue): String? {
        return when (decoded) {
            is ProviderHookValue.ObjectValue ->
                decoded.value.optString("nonFatalError").trim().ifBlank { null }
            else -> null
        }
    }

    /**
     * 提取 usage。usage 协议（评审 P1-6/P2-1，**不猜测 attempt、不继承全局计数**）：
     * - **新协议**：usage 对象（或顶层）携带 `attempt` / `attemptNumber`
     *   （provider 内部第几次尝试，从 1 开始）。同 attempt 的多次上报是流式
     *   部分更新（省略字段保留旧值）；统计层仅保留最终成功 attempt 的快照。
     * - **旧协议**：不携带 attempt 字段。语义为**整个逻辑请求的累计快照**
     *   （跨内部重试累计的最终数字），固定按 attempt 1 完整快照记账（后报覆盖
     *   先报，绝不把多个无 attempt 上报误累加）。内部按 attempt 逐次上报的
     *   插件必须迁移到新协议。
     * - 账本字段可空：缺省字段 = 未知，**绝不**用全局 current 计数填充（避免
     *   跨 attempt 继承造成虚假累计）；负值拒绝为未知。
     */
    internal fun extractUsage(decoded: ProviderHookValue): TokenUsage? {
        return when (decoded) {
            is ProviderHookValue.ObjectValue -> extractUsageFromJson(decoded.value)
            else -> null
        }
    }

    private fun JSONObject.hasAttemptField() = has("attempt") || has("attemptNumber")

    private fun JSONObject.hasAttempt() =
        hasAttemptField() || optJSONObject("usage")?.hasAttemptField() == true

    private fun JSONObject.attemptNumber(): Int? {
        // New plugins may put the ordinal on the envelope or inside usage. Reject conflicting
        // ordinals instead of assigning them to attempt 1 via clamping or integer wraparound.
        val sources = listOfNotNull(this, optJSONObject("usage")).filter { it.hasAttemptField() }
        return sources.map { source ->
            source.optTokenCountLong("attempt", "attemptNumber")
                ?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt() ?: return null
        }.distinct().singleOrNull()
    }

    private fun extractUsageFromJson(json: JSONObject): TokenUsage? {
        val source = json.optJSONObject("usage") ?: json
        val input = source.optTokenCountLong("input", "inputTokens")
        val malformedInput = input == null && (!source.isNull("input") || !source.isNull("inputTokens"))
        val cachedInput = if (malformedInput) null else source.optTokenCountLong("cachedInput", "cachedInputTokens")
        val output = source.optTokenCountLong("output", "outputTokens")
        val invalidRead = malformedInput || (cachedInput == null &&
            (!source.isNull("cachedInput") || !source.isNull("cachedInputTokens")))
        if (input == null && cachedInput == null && output == null && !invalidRead) return null
        val attemptPresent = json.hasAttempt()
        return TokenUsage(
            input = input,
            cachedInput = cachedInput,
            output = output,
            attempt = if (attemptPresent) json.attemptNumber() ?: return null else 1,
            attemptPresent = attemptPresent,
            invalidRead = invalidRead,
        )
    }

    private fun extractMessageChunks(decoded: ProviderHookValue): List<String> {
        return when (decoded) {
            ProviderHookValue.NullValue -> emptyList()
            is ProviderHookValue.TextValue ->
                if (decoded.value.isEmpty()) emptyList() else listOf(decoded.value)
            is ProviderHookValue.ObjectValue -> {
                val chunks = mutableListOf<String>()
                if (decoded.value.has("chunk") && !decoded.value.isNull("chunk")) {
                    decoded.value.optString("chunk").takeIf { it.isNotEmpty() }?.let(chunks::add)
                }
                decoded.value.optJSONArray("chunks")?.let { array ->
                    for (index in 0 until array.length()) {
                        array.optString(index).takeIf { it.isNotEmpty() }?.let(chunks::add)
                    }
                }
                if (decoded.value.has("text") && !decoded.value.isNull("text")) {
                    decoded.value.optString("text").takeIf { it.isNotEmpty() }?.let(chunks::add)
                } else if (decoded.value.has("content") && !decoded.value.isNull("content")) {
                    decoded.value.optString("content").takeIf { it.isNotEmpty() }?.let(chunks::add)
                }
                chunks
            }
            else -> emptyList()
        }
    }

    private fun decodeProviderHookValue(raw: kotlin.Any?): ProviderHookValue {
        return when (raw) {
            null,
            JSONObject.NULL -> ProviderHookValue.NullValue
            is JSONObject -> ProviderHookValue.ObjectValue(raw)
            is JSONArray -> ProviderHookValue.ArrayValue(raw)
            is String -> ProviderHookValue.TextValue(raw)
            is Boolean -> ProviderHookValue.BooleanValue(raw)
            is Number -> ProviderHookValue.NumberValue(raw)
            is Map<*, *> -> ProviderHookValue.ObjectValue(JSONObject(raw))
            is List<*> -> ProviderHookValue.ArrayValue(JSONArray(raw))
            else -> ProviderHookValue.TextValue(raw.toString())
        }
    }

    private fun jsonObjectOf(vararg entries: Pair<String, *>): JSONObject {
        return JSONObject().apply {
            entries.forEach { (key, value) -> put(key, value) }
        }
    }
}

internal data class TokenUsage(
    /** 可空（评审 P1-6）：缺省字段 = 未知，绝不继承全局累计计数。 */
    val input: Long?,
    val cachedInput: Long?,
    val output: Long?,
    val attempt: Int = 1,
    /** 上报是否显式携带 attempt 字段（新协议）；false = 旧协议累计快照。 */
    val attemptPresent: Boolean = false,
    val invalidRead: Boolean = false,
)

/**
 * ToolPkg hook 调用抽象（测试缝）：与 [PackageManager.runToolPkgMainHook] 相同的
 * 调用面。生产路径由 [ToolPkgJsAiProviderService.mainHookRunnerOverride] 为 null
 * 时走真实包管理器；测试注入假 runner 驱动真实 hook 编排层。
 */
internal fun interface ToolPkgMainHookRunner {
    suspend fun run(
        containerPackageName: String,
        functionName: String,
        event: String,
        pluginId: String?,
        inlineFunctionSource: String?,
        eventPayload: Map<String, Any?>,
        executionContextKey: String?,
        runtimeKind: String?,
        onIntermediateResult: ((Any?) -> Unit)?,
    ): Result<Any?>
}
