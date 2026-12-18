package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ModelRoutes
import com.ai.assistance.operit.api.chat.enhance.RouteTarget
import com.ai.assistance.operit.api.chat.enhance.RouteUse
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.getModelList
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.VoiceCallMessageText

/** Host-only, one turn. Do not put this selection into the assistant or conversation binding. */
class VoiceNoteRoute internal constructor(
    internal val owner: String,
    internal val targets: List<RouteTarget>,
    internal val firstIndex: Int,
    internal val ordered: Boolean
) {
    internal val firstId get() = targets.first().configId
}

internal object VoiceNoteInput {
    const val ROUTE_PATH = "设置 → 功能模型配置 → API 优先顺序 → 原声直传"
    const val ENABLE = "设置 → 模型与参数配置 → 模型支持音频解析"

    // Match the adapters constructed by AIServiceFactory and SubscriptionProviderFactory.
    // This checks transport only. A server can still reject a particular model or format.
    fun supportsChannel(config: ModelConfigData): Boolean {
        val channel = config.subscriptionChannel
        if (channel.isNotEmpty()) return channel == "gemini"
        val type = ApiProviderType.fromProviderTypeId(config.apiProviderTypeId.trim()) ?: return false
        return type !in setOf(ApiProviderType.OPENAI_CODEX, ApiProviderType.ANTHROPIC,
            ApiProviderType.ANTHROPIC_GENERIC, ApiProviderType.LLAMA_CPP)
    }

    fun available(config: ModelConfigData) = supportsChannel(config) && config.enableDirectAudioProcessing

    // Strip both the playable link and the sync locator from the request's history
    // projection. The current input and the saved message retain the original WAV.
    fun historyText(text: String): String {
        if (!text.contains(VoiceCallMessageText.DIRECT) && !text.contains(VoiceCallMessageText.DIRECT_CALL)) return text
        val withoutAudio = MediaLinkParser.transformLinkTags(text) { type, _, original ->
            if (type == "audio") "" else original
        }
        return ChatMarkupRegex.attachmentDataTag.replace(withoutAudio) {
            if (it.groupValues[3] == "audio/wav") "" else it.value
        }.trimEnd()
    }

    fun requireDirectAudio(config: ModelConfigData) {
        check(supportsChannel(config)) {
            val channel = if (config.apiProviderTypeId == ApiProviderType.OPENAI_CODEX.name) "Codex 登录" else "当前接入方式"
            "${channel}不支持原声直传。请到「$ROUTE_PATH」指定支持音频的模型，或选择转写＋分析。"
        }
        check(config.enableDirectAudioProcessing) {
            "请在「$ENABLE」为「${config.name}」打开开关，或在「$ROUTE_PATH」选择其他模型。"
        }
    }

    suspend fun resolve(context: Context, owner: String, configId: String?, modelIndex: Int?): VoiceNoteRoute {
        val settings = ModelRoutes(context, owner)
        val order = settings.order(RouteUse.VOICE)
        val models = ModelConfigManager(context)
        if (order.isNotEmpty()) {
            val now = System.currentTimeMillis()
            return select(owner, order, { settings.until(it) > now }, models::getModelConfig)
        }
        val mapping = if (configId.isNullOrBlank()) FunctionalConfigManager(context, assistantId = owner)
            .getConfigMappingForFunction(FunctionType.CHAT) else null
        val id = mapping?.configId ?: requireNotNull(configId)
        val index = mapping?.modelIndex ?: modelIndex ?: 0
        val original = checkNotNull(models.getModelConfig(id)) { "聊天模型已删除，请在「$ROUTE_PATH」选择模型。" }
        requireDirectAudio(original)
        val name = checkNotNull(getModelList(original.modelName).getOrNull(index)) {
            "原聊天模型已变更，请在「$ROUTE_PATH」选择模型。"
        }
        return VoiceNoteRoute(owner, listOf(RouteTarget(id, name)), index, ordered = false)
    }

    internal suspend fun select(
        owner: String, order: List<RouteTarget>, cooling: (RouteTarget) -> Boolean,
        load: suspend (String) -> ModelConfigData?
    ): VoiceNoteRoute {
        val allowed = mutableListOf<RouteTarget>()
        var firstIndex = -1
        var paused = false
        var disabled = false
        for (target in order) {
            val config = load(target.configId) ?: continue
            val index = getModelList(config.modelName).indexOf(target.model)
            if (index < 0 || !supportsChannel(config)) continue
            if (!config.enableDirectAudioProcessing) {
                disabled = true
                continue
            }
            if (cooling(target)) {
                paused = true
                continue
            }
            if (allowed.isEmpty()) firstIndex = index
            allowed += target
        }
        check(allowed.isNotEmpty()) {
            when {
                paused -> "可用的原声接口正在暂停，请稍后重试，或在「$ROUTE_PATH」调整顺序。"
                disabled -> "所选接口尚未开启音频解析，请到「$ENABLE」开启。"
                else -> "当前顺序中没有可传递原声的模型，请到「$ROUTE_PATH」指定支持音频的模型，或选择转写＋分析。"
            }
        }
        return VoiceNoteRoute(owner, allowed.toList(), firstIndex, ordered = true)
    }
}
