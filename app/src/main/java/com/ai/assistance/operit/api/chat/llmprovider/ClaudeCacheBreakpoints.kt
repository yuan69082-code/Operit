package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.data.model.ApiProviderType
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

/** Only act on the final request for a known endpoint. A cache write can cost more than plain input. */
internal object ClaudeCacheBreakpoints {
    private const val CONTROL = "cache_control"
    private const val MAX_BREAKPOINTS = 4
    private val routerModel = Regex("anthropic/claude-[a-z0-9][a-z0-9.-]*")
    private val customPolicies = setOf(
        "models", "route", "provider", "transforms", "plugins",
        "prompt_cache_options", "prompt_cache_key", "prompt_cache_breakpoint"
    )

    private data class Marker(val block: JSONObject, val generated: Boolean)

    fun isCurrentTurn(turn: PromptTurn): Boolean =
        CurrentRequestContext.isHostOnly(turn) || CurrentRequestContext.originalUserText(turn) != null

    private fun JSONObject.cacheTtl(): String? {
        val value = optJSONObject(CONTROL) ?: return null
        if (value.opt("type") != "ephemeral" || value.keys().asSequence().any { it != "type" && it != "ttl" }) {
            return null
        }
        return when {
            !value.has("ttl") || value.opt("ttl") == "5m" -> "5m"
            value.opt("ttl") == "1h" -> "1h"
            else -> null
        }
    }

    private fun JSONArray?.objects(): Sequence<JSONObject> =
        if (this == null) emptySequence() else (0 until length()).asSequence().mapNotNull { optJSONObject(it) }

    /** Count existing controls before adding any. Never target empty text,
     * thinking, redacted thinking or unrecognized future content blocks. */
    fun place(tools: JSONArray?, system: JSONArray?, messages: JSONArray,
              stableCount: Int, control: () -> JSONObject): Int {
        fun eligible(block: JSONObject): Boolean = when (block.opt("type")) {
            "text" -> (block.opt("text") as? String)?.isNotBlank() == true
            "tool_use", "tool_result", "image", "document" -> true
            else -> false
        }
        val contents = messages.objects().flatMap { it.optJSONArray("content").objects() }
        val existing = (tools.objects() + system.objects() + contents).count { it.has(CONTROL) }
        var added = 0
        fun mark(block: JSONObject?) {
            if (block == null || block.has(CONTROL) || existing + added >= MAX_BREAKPOINTS) return
            block.put(CONTROL, control())
            added++
        }
        fun lastContent(end: Int): JSONObject? {
            for (i in end - 1 downTo 0) {
                val blocks = messages.optJSONObject(i)?.optJSONArray("content") ?: continue
                blocks.objects().lastOrNull(::eligible)?.let { return it }
            }
            return null
        }
        mark(tools.objects().lastOrNull())
        mark(system.objects().lastOrNull(::eligible))
        if (stableCount in 1 until messages.length()) mark(lastContent(stableCount))
        mark(lastContent(messages.length()))
        return added
    }

    /** A top-level directive owns the last eligible block and one of the four slots.
     * Keep independent prefix controls, but never upgrade their TTL or edit a caller's block. */
    fun reconcileNative(
        request: JSONObject,
        provider: ApiProviderType,
        endpoint: String,
        generatedTools: JSONArray?,
        generatedSystem: JSONArray?,
        generatedMessages: JSONArray
    ) {
        if (provider != ApiProviderType.ANTHROPIC && provider != ApiProviderType.ANTHROPIC_GENERIC) return
        val tools = request.optJSONArray("tools")
        val system = request.optJSONArray("system")
        val messages = request.optJSONArray("messages")
        if (!request.has(CONTROL) && tools === generatedTools && system === generatedSystem &&
            messages === generatedMessages) return
        val target = runCatching { URI(EndpointCompleter.completeEndpoint(endpoint, provider).trim()) }
            .getOrNull() ?: return
        if (!target.scheme.equals("https", ignoreCase = true) ||
            !target.host.equals("api.anthropic.com", ignoreCase = true) ||
            (target.port != -1 && target.port != 443) || target.rawUserInfo != null ||
            target.rawQuery != null || target.rawFragment != null ||
            target.rawPath?.removeSuffix("/") != "/v1/messages") return
        val automatic = if (request.has(CONTROL)) request.cacheTtl() ?: return else null

        // Thinking rules can replace whole arrays. Only the original serializer's arrays are ours.
        val controls = mutableListOf<Marker>()
        fun collect(blocks: Sequence<JSONObject>, generated: Boolean) {
            for (block in blocks) if (block.has(CONTROL)) controls.add(Marker(block, generated))
        }
        collect(tools.objects(), tools === generatedTools)
        collect(system.objects(), system === generatedSystem)
        collect(messages.objects().flatMap { it.optJSONArray("content").objects() }, messages === generatedMessages)

        val terminal = messages?.optJSONObject(messages.length() - 1)?.optJSONArray("content")?.let {
            it.optJSONObject(it.length() - 1)
        }
        var slots = MAX_BREAKPOINTS - controls.count { !it.generated } - if (automatic != null) 1 else 0
        val firstShort = controls.indexOfFirst { !it.generated && it.block.cacheTtl() != "1h" }
        val lastLong = controls.indexOfLast { !it.generated && it.block.cacheTtl() != "5m" }
        // Prefer history over system over tools if a custom block already occupies a slot.
        for (index in controls.indices.reversed()) {
            val (block, generated) = controls[index]
            if (!generated) continue
            val ttlConflict = if (block.cacheTtl() == "1h") {
                firstShort in 0 until index
            } else {
                automatic == "1h" || index < lastLong
            }
            if (slots <= 0 || ttlConflict || (automatic != null && block === terminal)) {
                block.remove(CONTROL)
            } else {
                slots--
            }
        }
    }

    /** The user opted into automatic caching. Mark only text inside that already selected prefix,
     * using the same lifetime. Leave custom routing and explicit breakpoint policies alone. */
    fun markOpenRouterPrefix(
        request: JSONObject,
        provider: ApiProviderType,
        endpoint: String,
        turns: List<PromptTurn>
    ) {
        if (provider != ApiProviderType.OPENROUTER || request.cacheTtl() == null) return
        if (!routerModel.matches(request.optString("model")) ||
            EndpointCompleter.completeEndpoint(endpoint, provider).removeSuffix("/") !=
            "https://openrouter.ai/api/v1/chat/completions") return
        if (customPolicies.any(request::has)) return
        val messages = request.optJSONArray("messages") ?: return
        val current = turns.singleOrNull(::isCurrentTurn)?.content?.trim() ?: return
        fun hasMarker(block: JSONObject) = block.has(CONTROL) || block.has("prompt_cache_breakpoint")
        if (request.optJSONArray("tools").objects().any(::hasMarker) ||
            messages.objects().any { hasMarker(it) || it.optJSONArray("content").objects().any(::hasMarker) }) return

        // Do not guess a boundary from the last user role: tool continuations can add many blocks.
        // Only use the exact, unambiguous projected turn. Merged or transformed text stays intact.
        val boundary = (0 until messages.length()).singleOrNull { i ->
            val message = messages.optJSONObject(i)
            message?.opt("role") == "user" && message.opt("content") == current
        } ?: return
        fun mark(index: Int) {
            val message = messages.optJSONObject(index) ?: return
            val text = message.opt("content") as? String ?: return
            if (text.isBlank() || message.has("tool_calls")) return
            val block = JSONObject().put("type", "text").put("text", text)
                .put(CONTROL, request.getJSONObject(CONTROL))
            message.put("content", JSONArray().put(block))
        }
        var systemEnd = 0
        while (systemEnd < boundary && messages.optJSONObject(systemEnd)?.opt("role") == "system") systemEnd++
        if (systemEnd > 0) mark(systemEnd - 1)
        if (boundary > systemEnd) {
            when (messages.optJSONObject(boundary - 1)?.opt("role")) {
                "assistant", "user" -> mark(boundary - 1)
            }
        }
    }
}
