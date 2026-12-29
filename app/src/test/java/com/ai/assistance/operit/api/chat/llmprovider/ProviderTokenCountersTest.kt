package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.util.TokenCacheManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderTokenCountersTest {
    private val manager = TokenCacheManager()
    private val counters = ProviderTokenCounters()

    @Test fun readsAndWritesRemainInTheContextExactlyOnce() {
        val output = ProviderUsageNormalizer.openAiResponses(JSONObject(
            """{"input_tokens":12000,"input_tokens_details":{"cached_tokens":4000,"cache_write_tokens":7000},"output_tokens":42}"""
        ))!!
        counters.update(manager, output)
        assertEquals(12000L, manager.totalInputTokenCount)
        assertEquals(4000L, manager.cachedInputTokenCount)
        assertEquals(42L, manager.outputTokenCount)
        assertEquals(1000L, output.uncachedInputTokens)
    }

    @Test fun validatedRelayAliasesAreReadButMissingCacheIsNotZero() {
        val payload = JSONObject("""{"prompt_tokens":10000,"prompt_cache_hit_tokens":8000,"prompt_cache_miss_tokens":2000}""")
        counters.update(manager, ProviderUsageNormalizer.openAiChatCompletions(payload, providerId = "DEEPSEEK")!!)
        assertEquals(8000L, manager.cachedInputTokenCount)
        counters.update(manager, ProviderUsageNormalizer.openAiChatCompletions(payload, providerId = "OPENAI_GENERIC")!!)
        assertEquals(8000L, manager.cachedInputTokenCount)
        payload.remove("prompt_cache_hit_tokens")
        counters.update(manager, ProviderUsageNormalizer.openAiChatCompletions(payload, providerId = "OPENAI_GENERIC")!!)
        assertEquals(-1L, manager.cachedInputTokenCount)
        assertEquals(10000L, manager.totalInputTokenCount)
    }

    @Test fun claudeMessageDeltaPreservesBothCacheComponents() {
        val start = JSONObject("""{"input_tokens":1000,"cache_read_input_tokens":4000,"cache_creation_input_tokens":7000}""")
        val delta = JSONObject("""{"output_tokens":20}""")
        counters.update(manager, ProviderUsageNormalizer.anthropic(start)!!, overwriteOutput = false)
        counters.update(manager, ProviderUsageNormalizer.anthropic(delta)!!)
        assertEquals(12000L, manager.totalInputTokenCount)
        assertEquals(4000L, manager.cachedInputTokenCount)
        assertEquals(20L, manager.outputTokenCount)
    }

    @Test fun geminiThinkingIsMergedOnceAndMissingThoughtsRemainUnknown() {
        val initial = ProviderUsageNormalizer.gemini(JSONObject(
            """{"promptTokenCount":10000,"cachedContentTokenCount":4000,"candidatesTokenCount":500}"""
        ))!!
        counters.update(manager, initial)
        assertEquals(500L, manager.outputTokenCount)
        assertNull(initial.billableOutputTokens)
        val thoughts = ProviderUsageNormalizer.gemini(JSONObject("""{"thoughtsTokenCount":200}"""))!!
        repeat(2) { counters.update(manager, thoughts) }
        assertEquals(700L, manager.outputTokenCount)
        assertEquals(10000L, manager.totalInputTokenCount)
        assertEquals(4000L, manager.cachedInputTokenCount)
        ProviderTokenCounters().update(manager, initial)
        assertEquals(500L, manager.outputTokenCount)
    }
}
