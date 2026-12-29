package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ApiProviderType
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatStreamUsageTest {
    @Test fun onlyKnownChatHostsAndPathsAreEnrolled() {
        assertTrue(ChatStreamUsage.supportedEndpoint(ApiProviderType.ALIYUN,
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"))
        assertTrue(ChatStreamUsage.supportedEndpoint(ApiProviderType.OPENAI_GENERIC,
            "https://API.OPENAI.COM/v1/chat/completions/"))
        for (endpoint in listOf("https://api.openai.com/v1/responses",
            "https://api.openai.com.other.invalid/v1/chat/completions",
            "https://relay.invalid/api.openai.com/v1/chat/completions",
            "https://api.openai.com@relay.invalid/v1", "https://api.openai.com:4433/v1", "")) {
            assertFalse(ChatStreamUsage.supportedEndpoint(ApiProviderType.OPENAI_GENERIC, endpoint))
        }
        assertFalse(ChatStreamUsage.supportedEndpoint(ApiProviderType.SILICONFLOW,
            "https://api.siliconflow.cn/v1/chat/completions"))
    }

    @Test fun explicitChoiceAndOtherOptionsSurvive() {
        val options = JSONObject().put("include_obfuscation", false)
        val request = JSONObject().put("stream", true).put("stream_options", options)
        ChatStreamUsage.request(request)
        assertTrue(options.getBoolean("include_usage"))
        assertFalse(options.getBoolean("include_obfuscation"))
        options.put("include_usage", false)
        ChatStreamUsage.request(request)
        assertFalse(options.getBoolean("include_usage"))
        assertSame(options, request.get("stream_options"))
    }

    @Test fun noChangeToNonStreamingOrCustomValues() {
        val request = JSONObject().put("stream", false)
        ChatStreamUsage.request(request)
        assertFalse(request.has("stream_options"))
        request.put("stream", true).put("stream_options", "custom")
        ChatStreamUsage.request(request)
        assertEquals("custom", request.getString("stream_options"))
    }
}
