package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ApiProviderType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeCacheBreakpointsTest {
    private val router = "https://openrouter.ai/api/v1/chat/completions"
    private val anthropic = "https://api.anthropic.com/v1/messages"
    private val key = "cache_control"

    private fun control(ttl: String? = null) = JSONObject().put("type", "ephemeral").apply {
        if (ttl != null) put("ttl", ttl)
    }

    private fun message(role: String, content: Any) = JSONObject().put("role", role).put("content", content)
    private fun text(content: String) = JSONObject().put("type", "text").put("text", content)
    private fun turns(input: String = "下一步") = CurrentRequestContext.project(
        CurrentRequestContext.stage(
            listOf(PromptTurn(PromptTurnKind.SYSTEM, "合成角色")) +
                if (input.isBlank()) emptyList() else listOf(PromptTurn(PromptTurnKind.USER, input)),
            RuntimeContextSections("指导", "时间=09:10")
        ), input
    )

    private fun routerRequest(current: String) = JSONObject()
        .put("model", "anthropic/claude-sonnet-4.6").put(key, control())
        .put("messages", JSONArray().put(message("system", "角色")).put(message("system", "指导"))
            .put(message("user", "历史一")).put(message("assistant", "历史二"))
            .put(message("user", current)))

    @Test fun automaticCachingKeepsItsOwnTtlAndStablePrefixDuringToolContinuations() {
        for (input in listOf("", "下一步")) for (ttl in listOf(null, "5m", "1h")) {
            val history = turns(input)
            val request = routerRequest(history.last().content)
            val original = control(ttl)
            request.put(key, original)
            val messages = request.getJSONArray("messages")
            val tail = messages.getJSONObject(4).toString()
            repeat(12) { i ->
                messages.put(message("assistant", "").put("tool_calls", JSONArray().put(JSONObject().put("id", "t$i"))))
                messages.put(message("tool", "回执$i").put("tool_call_id", "t$i"))
            }
            val before = messages.getJSONObject(28).toString()
            ClaudeCacheBreakpoints.markOpenRouterPrefix(request, ApiProviderType.OPENROUTER, "https://openrouter.ai/api/v1", history)
            assertSame(original, request.getJSONObject(key))
            for ((i, content) in listOf(1 to "指导", 3 to "历史二")) {
                val block = messages.getJSONObject(i).getJSONArray("content").getJSONObject(0)
                assertEquals(content, block.getString("text"))
                assertEquals(original.toString(), block.getJSONObject(key).toString())
            }
            assertEquals(tail, messages.getJSONObject(4).toString())
            assertEquals(before, messages.getJSONObject(28).toString())
            val once = request.toString()
            ClaudeCacheBreakpoints.markOpenRouterPrefix(request, ApiProviderType.OPENROUTER, router, history)
            assertEquals(once, request.toString())
        }
    }

    @Test fun noOptInOrKnownRouteMeansNoNewCacheWrites() {
        val history = turns()
        fun unchanged(url: String = router, provider: ApiProviderType = ApiProviderType.OPENROUTER,
                      edit: JSONObject.() -> Unit = {}) {
            val request = routerRequest(history.last().content).apply(edit)
            val before = request.toString()
            ClaudeCacheBreakpoints.markOpenRouterPrefix(request, provider, url, history)
            assertEquals(before, request.toString())
        }
        unchanged { remove(key) }
        unchanged { put(key, false) }
        unchanged { put(key, control("12h")) }
        unchanged { put(key, control().put("scope", "custom")) }
        unchanged { put("model", "openai/gpt-5") }
        unchanged { put("model", "anthropic/claude-sonnet-4.6:online") }
        unchanged { put("models", JSONArray().put("openai/gpt-5")) }
        unchanged { put("prompt_cache_key", "custom") }
        unchanged { put("provider", JSONObject().put("order", JSONArray().put("custom"))) }
        unchanged { put("tools", JSONArray().put(JSONObject().put(key, control("1h")))) }
        unchanged { getJSONArray("messages").getJSONObject(0).put("content", JSONArray().put(text("角色").put(key, control()))) }
        unchanged { getJSONArray("messages").getJSONObject(4).put("content", "合并后的新内容") }
        unchanged { getJSONArray("messages").put(message("user", history.last().content)) }
        unchanged(provider = ApiProviderType.NOUS_PORTAL)
        unchanged(provider = ApiProviderType.OPENAI_GENERIC)
        unchanged("https://openrouter.ai.invalid/api/v1/chat/completions")
        unchanged("https://openrouter.ai/api/v1/responses")
        unchanged("http://openrouter.ai/api/v1/chat/completions")
    }

    private fun nativeRequest(ttl: String?) = JSONObject()
        .put("tools", JSONArray().put(JSONObject().put("name", "clock").put(key, control(ttl))))
        .put("system", JSONArray().put(text("固定").put(key, control(ttl))))
        .put("messages", JSONArray()
            .put(message("assistant", JSONArray().put(text("历史").put(key, control(ttl)))))
            .put(message("user", JSONArray().put(text("当前输入").put(key, control(ttl))))))

    private fun reconcile(request: JSONObject, endpoint: String = anthropic, type: ApiProviderType = ApiProviderType.ANTHROPIC,
                          tools: JSONArray? = request.optJSONArray("tools")) {
        ClaudeCacheBreakpoints.reconcileNative(request, type, endpoint, tools,
            request.getJSONArray("system"), request.getJSONArray("messages"))
    }

    @Test fun explicitNativeMarkersRespectTheAutomaticSlotAndNeverUpgradeFiveMinutePrefixes() {
        for (hostTtl in listOf(null, "1h")) for (autoTtl in listOf(null, "1h")) {
            val root = control(autoTtl)
            val request = nativeRequest(hostTtl).put(key, root)
            reconcile(request)
            assertSame(root, request.getJSONObject(key))
            val messages = request.getJSONArray("messages")
            val stable = listOf(request.getJSONArray("tools").getJSONObject(0), request.getJSONArray("system").getJSONObject(0),
                messages.getJSONObject(0).getJSONArray("content").getJSONObject(0))
            for (block in stable) {
                if (autoTtl == "1h" && hostTtl != "1h") assertFalse(block.has(key))
                else assertEquals(control(hostTtl).toString(), block.getJSONObject(key).toString())
            }
            assertFalse(messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).has(key))
        }
    }

    @Test fun preMarkedHistoryAndIneligibleBlocksDoNotCreateAFifthMarker() {
        val preexisting = text("history").put(key, control("1h"))
        val eligible = text("before context")
        val blank = text("   ")
        val thought = JSONObject().put("type", "thinking")
        val redacted = JSONObject().put("type", "redacted_thinking")
        val current = text("current")
        val messages = JSONArray()
            .put(message("user", JSONArray().put(preexisting)))
            .put(message("assistant", JSONArray().put(eligible).put(thought).put(redacted).put(blank)))
            .put(message("user", JSONArray().put(current)))
        val system = JSONArray().put(text("fixed"))
        val tools = JSONArray().put(JSONObject().put("name", "test"))
        assertEquals(3, ClaudeCacheBreakpoints.place(tools, system, messages, 2) { control() })
        assertTrue(eligible.has(key))
        assertTrue(listOf(blank, thought, redacted, current).none { it.has(key) })
        assertEquals("1h", preexisting.getJSONObject(key).getString("ttl"))
        assertEquals(0, ClaudeCacheBreakpoints.place(tools, system, messages, 2) { control() })
    }

    @Test fun manualToolsKeepTheirSlotsAndNeverReceiveHostMarkers() {
        val custom = JSONArray()
        repeat(2) { custom.put(JSONObject().put("name", "tool$it").put(key, control())) }
        val request = nativeRequest(null).put("tools", custom).put(key, control())
        val original = custom.toString()
        reconcile(request, tools = null)
        assertEquals(original, custom.toString())
        assertFalse(request.getJSONArray("system").getJSONObject(0).has(key))
        assertTrue(request.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(0).has(key))
        assertFalse(request.getJSONArray("messages").getJSONObject(1).getJSONArray("content").getJSONObject(0).has(key))
    }

    @Test fun defaultNativeMarkersAndUnknownRelaysStayUntouched() {
        val request = nativeRequest("1h")
        val original = request.toString()
        reconcile(request)
        assertEquals(original, request.toString())
        request.put(key, control())
        val before = request.toString()
        reconcile(request, "https://api.anthropic.com.relay.test/v1/messages")
        reconcile(request, "https://api.anthropic.com.relay.test/v1/messages", ApiProviderType.ANTHROPIC_GENERIC)
        assertEquals(before, request.toString())
    }
}
