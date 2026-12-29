package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ApiProviderType
import java.net.URI
import org.json.JSONObject

/** Chat Completions only. A compatible schema alone does not establish support. */
internal object ChatStreamUsage {
    private val dashScopeHosts = setOf(
        "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com"
    )

    fun supportedEndpoint(provider: ApiProviderType, endpoint: String): Boolean {
        if (provider != ApiProviderType.ALIYUN && provider != ApiProviderType.OPENAI_GENERIC) return false
        val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, true) || uri.userInfo != null || uri.port !in setOf(-1, 443)) return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty().trimEnd('/')
        if (host in dashScopeHosts) return path in setOf(
            "/compatible-mode/v1", "/compatible-mode/v1/chat/completions"
        )
        return provider == ApiProviderType.OPENAI_GENERIC && host == "api.openai.com" &&
            path in setOf("", "/v1", "/v1/chat/completions")
    }

    fun request(request: JSONObject) {
        if (!request.optBoolean("stream", false)) return
        // Keep an explicit false and unrelated options (e.g. obfuscation).
        if (!request.has("stream_options")) request.put("stream_options", JSONObject())
        val options = request.optJSONObject("stream_options") ?: return
        if (!options.has("include_usage")) options.put("include_usage", true)
    }
}
