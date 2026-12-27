package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.MultiServiceManager.ServiceLease
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.chat.hooks.withContent
import com.ai.assistance.operit.core.companion.SubjectMaterialBudget
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.stream.Stream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/**
 * The caller keeps the full transcript across tool calls. After a handoff only
 * replay opaque tags actually returned by this route in this execution. History
 * can be folded or reordered, so positions and provider names cannot prove origin.
 */
internal class RouteProtocolHistory(
    private var target: RouteTarget,
    order: List<RouteTarget> = listOf(target),
    provider: ApiProviderType? = null
) {
    private var switched = target != order.first()
    // A fresh primary may inherit completed turns from a route used during cooldown.
    private val checkPrimaryHistory = provider != null && order.size > 1
    // Persisted turns identify provider and model, but not the account/config ID.
    private var startingProvider = provider?.takeIf {
        order.count { candidate -> candidate.model == target.model } == 1
    }
    private val issued = mutableSetOf<ByteString>()

    fun select(next: RouteTarget) {
        if (next == target) return
        switched = true
        startingProvider = null
        target = next
        issued.clear()
    }

    fun project(history: List<PromptTurn>): List<PromptTurn> {
        // Keep the primary's current tool loop intact, as in Gemini's history preparation.
        // Only a handoff in this execution requires checking its current replies by receipt.
        val end = if (switched) history.size else {
            if (!checkPrimaryHistory) return history
            history.indexOfLast {
                (it.kind == PromptTurnKind.USER || it.kind == PromptTurnKind.SUMMARY) && it.content.isNotBlank()
            }
        }
        if (end <= 0) return history
        return history.mapIndexed { index, turn ->
            if (index >= end || !turn.content.contains("<meta", ignoreCase = true)) return@mapIndexed turn
            val reply = turn.kind == PromptTurnKind.ASSISTANT || turn.kind == PromptTurnKind.TOOL_CALL
            if (!switched && !reply) return@mapIndexed turn
            if (reply && startingProvider?.let { provider ->
                turn.metadata[PromptTurn.SOURCE_PROVIDER_METADATA_KEY] == provider.name &&
                    turn.metadata[PromptTurn.SOURCE_MODEL_METADATA_KEY] == target.model
            } == true) return@mapIndexed turn
            var removed = false
            val text = protocolTag.replace(turn.content) { tag ->
                if (reply && tag.value.encodeUtf8().sha256() in issued) tag.value
                else { removed = true; "" }
            }
            if (removed) turn.withContent(text.trimEnd()) else turn
        }
    }

    // Both native emitters deliver a complete tag in one chunk. Keep only digests
    // and publish them after successful collection, never on failure/cancellation.
    fun beginReply(): Receipt? = if (switched) Receipt() else null

    inner class Receipt internal constructor() {
        private val source = target
        private val tags = mutableSetOf<ByteString>()
        fun observe(chunk: String) {
            if (chunk.contains("<meta", ignoreCase = true))
                protocolTag.findAll(chunk).forEach { tags.add(it.value.encodeUtf8().sha256()) }
        }
        fun commit() {
            if (source == target) issued.addAll(tags)
        }
    }

    private companion object {
        // Opaque payloads can be large. Match them without recursive backtracking.
        val protocolTag = Regex(
            """<meta\b(?=[^>]*\bprovider\s*=\s*["'](?:gemini:thought_signature|openai:responses_reasoning|openai:responses_output_item)["'])[^>]*+>[^<]*+</meta>""",
            RegexOption.IGNORE_CASE
        )
    }
}

/** One execution owns its leases. Only the send is retried, never its caller. */
internal class OrderedModelService(
    private val use: RouteUse,
    private val routes: ModelRoutes,
    private val order: List<RouteTarget>,
    private val primary: RouteTarget,
    first: ServiceLease,
    private val open: suspend (RouteTarget) -> ServiceLease?
) : AIService by first.service {
    private val leases = mutableMapOf(primary to first)
    private val cancelled = CompletableDeferred<Unit>()
    private val protocol = RouteProtocolHistory(primary, order, first.modelConfig.apiProviderType)
    @Volatile var activeTarget: RouteTarget = primary
        private set
    @Volatile var active: ServiceLease = first
        private set

    suspend fun closeAll() {
        leases.values.forEach { it.close() }
    }
    override val inputTokenCount get() = active.service.inputTokenCount
    override val cachedInputTokenCount get() = active.service.cachedInputTokenCount
    override val outputTokenCount get() = active.service.outputTokenCount
    override val providerModel get() = active.service.providerModel
    override fun resetTokenCounts() = active.service.resetTokenCounts()
    override fun cancelStreaming() {
        cancelled.complete(Unit)
        active.service.cancelStreaming()
    }
    override suspend fun countLocalTextTokens(text: String) = active.service.countLocalTextTokens(text)
    override suspend fun calculateInputTokens(chatHistory: List<PromptTurn>, availableTools: List<ToolPrompt>?) =
        active.service.calculateInputTokens(protocol.project(chatHistory), availableTools)

    override suspend fun sendMessage(
        context: Context, chatHistory: List<PromptTurn>, modelParameters: List<ModelParameter<*>>,
        enableThinking: Boolean, stream: Boolean, availableTools: List<ToolPrompt>?,
        preserveThinkInHistory: Boolean, onTokensUpdated: suspend (Long, Long, Long) -> Unit,
        onUsageReported: (suspend (ProviderUsageSnapshot, Int) -> Unit)?,
        onNonFatalError: suspend (String) -> Unit, enableRetry: Boolean, recordTokenUsage: Boolean,
        onUsageFinalized: (suspend (Int?) -> Unit)?
    ): Stream<String> = com.ai.assistance.operit.util.stream.stream {
        var emitted = false
        var nextUsageAttempt = 0
        fun checkActive() {
            if (cancelled.isCompleted) throw CancellationException("已取消当前模型请求")
        }
        RoutePolicy.run(order, ready = { target ->
            checkActive()
            if (routes.until(target) > System.currentTimeMillis()) false
            else {
                if (target !in leases) open(target)?.let { leases[target] = it }
                target in leases
            }
        }, cool = { target, wait -> routes.cool(target, System.currentTimeMillis(), wait) },
            emitted = { emitted || cancelled.isCompleted },
            notice = { message ->
                AppLogger.w("ModelRoutes", "${use.label} · $message")
                onNonFatalError(message)
                if (use != RouteUse.CHAT) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(context.applicationContext, "${use.label} · $message",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }, pause = {
                withTimeoutOrNull(it) { cancelled.await() }
                checkActive()
            }, earliest = { routes.earliest(order) }) { target ->
            val lease = leases.getValue(target)
            val config = lease.modelConfig
            activeTarget = target
            active = lease
            checkActive()
            protocol.select(target)
            val history = protocol.project(chatHistory)
            val receipt = protocol.beginReply()
            if (use == RouteUse.SUBJECT || use == RouteUse.SCENE) {
                val size = SubjectMaterialBudget.estimate(history.joinToString("") { it.content })
                require(size + config.maxTokens <= (config.contextLength * 1024).toLong()) {
                    "梦境请求超出所选模型窗口，未发送；已有片段仍保留"
                }
            }
            // Each provider starts counting attempts at one. Keep failed A:1
            // separate from B:1, including when B returns text without usage.
            val attempts = mutableMapOf<Int, Int>()
            fun usageId(local: Int) = attempts.getOrPut(local) { ++nextUsageAttempt }
            var success: Int? = null
            lease.service.sendMessage(
                context = context, chatHistory = history, modelParameters = lease.modelParameters,
                enableThinking = enableThinking, stream = stream || config.apiProviderType == ApiProviderType.OPENAI_CODEX,
                availableTools = availableTools, preserveThinkInHistory = preserveThinkInHistory,
                onTokensUpdated = onTokensUpdated,
                onUsageReported = onUsageReported?.let { report ->
                    { value, attempt -> report(value, usageId(attempt)) }
                },
                onNonFatalError = onNonFatalError, enableRetry = false, recordTokenUsage = recordTokenUsage,
                onUsageFinalized = { attempt -> success = attempt?.let(::usageId) }
            ).collect { chunk ->
                checkActive()
                if (chunk.isNotEmpty()) {
                    // From here even a collector/storage exception must propagate untouched.
                    emitted = true
                    receipt?.observe(chunk)
                    emit(chunk)
                }
            }
            checkActive()
            if (!emitted) throw IOException("模型接口没有返回内容")
            receipt?.commit()
            onUsageFinalized?.invoke(success)
        }
    }
}
