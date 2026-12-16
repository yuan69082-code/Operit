package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.MultiServiceManager.ServiceLease
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.withContent
import com.ai.assistance.operit.core.companion.SubjectMaterialBudget
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.stream.Stream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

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
    private val cancelled = AtomicBoolean(false)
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
        cancelled.set(true)
        active.service.cancelStreaming()
    }
    override suspend fun countLocalTextTokens(text: String) = active.service.countLocalTextTokens(text)
    override suspend fun calculateInputTokens(chatHistory: List<PromptTurn>, availableTools: List<ToolPrompt>?) =
        active.service.calculateInputTokens(chatHistory, availableTools)

    override suspend fun sendMessage(
        context: Context, chatHistory: List<PromptTurn>, modelParameters: List<ModelParameter<*>>,
        enableThinking: Boolean, stream: Boolean, availableTools: List<ToolPrompt>?,
        preserveThinkInHistory: Boolean, onTokensUpdated: suspend (Long, Long, Long) -> Unit,
        onUsageReported: (suspend (ProviderUsageSnapshot, Int) -> Unit)?,
        onNonFatalError: suspend (String) -> Unit, enableRetry: Boolean, recordTokenUsage: Boolean,
        onUsageFinalized: (suspend (Int?) -> Unit)?
    ): Stream<String> = com.ai.assistance.operit.util.stream.stream {
        var emitted = false
        fun checkActive() {
            if (cancelled.get()) throw CancellationException("已取消当前模型请求")
        }
        RoutePolicy.run(order, ready = { target ->
            checkActive()
            if (routes.until(target) > System.currentTimeMillis()) false
            else {
                if (target !in leases) open(target)?.let { leases[target] = it }
                target in leases
            }
        }, cool = { routes.cool(it, System.currentTimeMillis()) }, emitted = { emitted || cancelled.get() },
            notice = { message ->
                AppLogger.w("ModelRoutes", "${use.label} · $message")
                onNonFatalError(message)
                if (use != RouteUse.CHAT) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(context.applicationContext, "${use.label} · $message",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }, pause = { delay(it) }, earliest = { routes.earliest(order) }) { target ->
            val lease = leases.getValue(target)
            val config = lease.modelConfig
            val switched = active !== lease
            activeTarget = target
            active = lease
            checkActive()
            val history = if (target == primary && !switched) chatHistory else chatHistory.map { turn ->
                turn.withContent(ChatUtils.stripOpenAiResponsesProtocolMeta(
                    ChatUtils.stripGeminiThoughtSignatureMeta(turn.content)))
            }
            if (use == RouteUse.SUBJECT || use == RouteUse.SCENE) {
                val size = SubjectMaterialBudget.estimate(history.joinToString("") { it.content })
                require(size + config.maxTokens <= (config.contextLength * 1024).toLong()) {
                    "梦境请求超出所选模型窗口，未发送；已有片段仍保留"
                }
            }
            lease.service.sendMessage(
                context = context, chatHistory = history, modelParameters = lease.modelParameters,
                enableThinking = enableThinking, stream = stream || config.apiProviderType == ApiProviderType.OPENAI_CODEX,
                availableTools = availableTools, preserveThinkInHistory = preserveThinkInHistory,
                onTokensUpdated = onTokensUpdated, onUsageReported = onUsageReported,
                onNonFatalError = onNonFatalError, enableRetry = false, recordTokenUsage = recordTokenUsage,
                onUsageFinalized = onUsageFinalized
            ).collect { chunk ->
                checkActive()
                if (chunk.isNotEmpty()) {
                    // From here even a collector/storage exception must propagate untouched.
                    emitted = true
                    emit(chunk)
                }
            }
            checkActive()
            if (!emitted) throw IOException("模型接口没有返回内容")
        }
    }
}
