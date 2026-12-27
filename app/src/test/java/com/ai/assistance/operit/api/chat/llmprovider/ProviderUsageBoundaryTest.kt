package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.util.TokenCacheManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderUsageBoundaryTest {
    @Test fun siliconFlowCountersAgreeWithDetailsOrRevokeTheSplit() {
        val usage = JSONObject(
            """{"prompt_tokens":100,"prompt_cache_hit_tokens":30,"prompt_cache_miss_tokens":70}"""
        )
        fun snapshot() = ProviderUsageNormalizer.openAiChatCompletions(usage, providerId = "SILICONFLOW")!!
        val first = snapshot()
        assertEquals(30L, first.cachedInputTokens)
        assertEquals(70L, first.uncachedInputTokens)
        assertEquals(30L, ProviderUsageNormalizer.openAiChatCompletions(usage, providerId = "OPENAI_GENERIC")!!.cachedInputTokens)
        val details = JSONObject().put("cached_tokens", 30)
        usage.put("prompt_tokens_details", details)
        assertEquals(first, snapshot())
        for (bad in listOf(56, -1, 0.25)) {
            details.put("cached_tokens", bad)
            assertNull(snapshot().cachedInputTokens)
            assertNull(snapshot().uncachedInputTokens)
            assertEquals(100L, snapshot().totalInputTokens)
        }
    }

    @Test fun dashScopeExplicitWritesArePartOfInputOnlyOnce() {
        val details = JSONObject("""{"cached_tokens":30,"cache_creation_input_tokens":50}""")
        val usage = JSONObject().put("prompt_tokens", 100).put("prompt_tokens_details", details)
        fun direct() = ProviderUsageNormalizer.openAiChatCompletions(usage, providerId = "ALIYUN")!!
        assertTrue(direct().cacheWriteSeparateBilling)
        assertEquals(20L, direct().uncachedInputTokens)
        assertEquals(30L, direct().cachedInputTokens)
        assertEquals(50L, direct().cacheWriteTokens)
        val generic = ProviderUsageNormalizer.openAiChatCompletions(usage, providerId = "OPENAI_GENERIC")!!
        assertFalse(generic.cacheWriteSeparateBilling)
        assertEquals(70L, generic.uncachedInputTokens)
        details.put("cache_creation_input_tokens", 71)
        assertNull(direct().uncachedInputTokens)
        assertNull(direct().cachedInputTokens)
        assertNull(direct().cacheWriteTokens)
        details.put("cache_creation_input_tokens", 0)
        assertEquals(0L, direct().cacheWriteTokens)
        details.remove("cache_creation_input_tokens")
        assertNull(direct().cacheWriteTokens)
        assertEquals(70L, direct().uncachedInputTokens)
    }

    @Test fun responsesAcceptChatUsageWithoutInventingNumbersForMissingFields() {
        val usage = JSONObject("""{"prompt_tokens":100,"prompt_tokens_details":{"cached_tokens":30}}""")
        fun counts() = OpenAIResponsesPayloadAdapter.parseUsageCounts(usage)!!
        val reported = ProviderUsageNormalizer.openAiResponses(usage)!!
        assertEquals(30L, reported.cachedInputTokens)
        assertEquals(reported.totalInputTokens, counts().totalInputTokens)
        assertEquals(reported.uncachedInputTokens, counts().actualInputTokens)
        assertEquals(-1L, counts().outputTokens)
        usage.put("completion_tokens", 0).put("output_tokens", 0)
        assertEquals(0L, counts().outputTokens)
        usage.put("input_tokens", 77)
        assertEquals(-1L, counts().totalInputTokens)
        assertEquals(-1L, counts().cachedInputTokens)
        assertEquals(-1L, counts().actualInputTokens)
        usage.put("input_tokens", 100).put("output_tokens", 12)
        assertNull(ProviderUsageNormalizer.openAiResponses(usage)!!.outputTokens)
        assertEquals(-1L, counts().outputTokens)
    }

    @Test fun claudeContradictionsRevokeOnlyAffectedCumulativeCounters() {
        fun usage(body: String) = ProviderUsageNormalizer.anthropic(JSONObject(body))!!
        val start = usage("""{"input_tokens":20,"cache_read_input_tokens":30,"cache_creation_input_tokens":50}""")
        val invalid = usage(
            """{"output_tokens":10,"cache_creation_input_tokens":50,"cache_creation":{
                "ephemeral_5m_input_tokens":35,"ephemeral_1h_input_tokens":25}}"""
        )
        val merged = ProviderUsageNormalizer.merge(start, invalid)
        assertNull(merged.cacheWriteTokens)
        assertNull(merged.totalInputTokens)
        assertEquals(30L, merged.cachedInputTokens)
        assertEquals(10L, merged.outputTokens)
        val readConflict = usage("""{"cache_read_input_tokens":30,"cached_tokens":12}""")
        val neither = ProviderUsageNormalizer.merge(merged, readConflict)
        assertNull(neither.cachedInputTokens)
        assertNull(neither.totalInputTokens)
        val later = ProviderUsageNormalizer.merge(neither, usage("""{"output_tokens":15}"""))
        assertNull(later.cacheWriteTokens)
        assertNull(later.cachedInputTokens)
        val fixed = usage("""{"cache_read_input_tokens":0,"cache_creation_input_tokens":0}""")
        assertEquals(20L, ProviderUsageNormalizer.merge(later, fixed).totalInputTokens)
    }

    @Test fun claudeConfirmedReadsRemainVisibleWithoutInventingMissingWrites() {
        val usage = ProviderUsageNormalizer.anthropic(
            JSONObject("""{"input_tokens":20,"cache_read_input_tokens":30,"output_tokens":10}""")
        )!!
        val manager = TokenCacheManager()
        ProviderTokenCounters().update(manager, usage)
        assertEquals(30L, manager.cachedInputTokenCount)
        assertTrue(manager.totalInputTokenCount >= 50L)
        assertNull(usage.cacheWriteTokens)
        assertNull(usage.totalInputTokens)
    }

    @Test fun geminiInvalidCumulativeReadIsDistinctFromOmissionAndZero() {
        fun usage(body: String) = ProviderUsageNormalizer.gemini(JSONObject(body))!!
        val first = usage("""{"promptTokenCount":100,"cachedContentTokenCount":30,"candidatesTokenCount":8}""")
        val late = usage("""{"thoughtsTokenCount":2}""")
        val valid = ProviderUsageNormalizer.merge(first, late)
        assertEquals(30L, valid.cachedInputTokens)
        assertEquals(10L, valid.billableOutputTokens)
        for (bad in listOf("""{"promptTokenCount":100,"cachedContentTokenCount":130}""",
            """{"cachedContentTokenCount":-3}""")) {
            val invalid = ProviderUsageNormalizer.merge(valid, usage(bad))
            assertNull(invalid.cachedInputTokens)
            assertNull(invalid.uncachedInputTokens)
            assertEquals(100L, invalid.totalInputTokens)
            assertEquals(10L, invalid.billableOutputTokens)
            val zero = ProviderUsageNormalizer.merge(invalid, usage("""{"cachedContentTokenCount":0}"""))
            assertEquals(0L, zero.cachedInputTokens)
            assertEquals(100L, zero.uncachedInputTokens)
        }
    }
}
