package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelConfigData

/** The switch alone cannot make a text-only request adapter carry a WAV. */
internal object VoiceNoteInput {
    fun requireDirectAudio(config: ModelConfigData) {
        check(config.enableDirectAudioProcessing) { "请在聊天模型设置中开启「直接音频处理」，或选择转写＋分析" }
        val channel = config.subscriptionChannel
        val supported = if (channel.isNotEmpty()) channel == "gemini" else {
            val type = ApiProviderType.fromProviderTypeId(config.apiProviderTypeId)
            type != null && type !in setOf(ApiProviderType.OPENAI_CODEX, ApiProviderType.ANTHROPIC,
                ApiProviderType.ANTHROPIC_GENERIC, ApiProviderType.LLAMA_CPP)
        }
        check(supported) { "当前接入方式不能传递原声，请切换支持音频输入的聊天模型" }
    }
}
