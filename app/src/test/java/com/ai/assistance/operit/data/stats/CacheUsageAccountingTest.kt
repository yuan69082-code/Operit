package com.ai.assistance.operit.data.stats

import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.dao.TokenUsageModelAggregateRow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheUsageAccountingTest {
    private fun chat(body: String, provider: String) =
        ProviderUsageNormalizer.openAiChatCompletions(JSONObject(body), providerId = provider)!!

    @Test fun relayMissIncludesAnyNewlyCachedInput() {
        val usage = chat("""{"prompt_tokens":1000,"prompt_cache_hit_tokens":600,"prompt_cache_miss_tokens":400,
            "prompt_tokens_details":{"cached_tokens":600,"cache_write_tokens":100}}""", "OPENROUTER")
        assertEquals(300L, usage.uncachedInputTokens)
        assertEquals(600L, usage.cachedInputTokens)
        assertEquals(100L, usage.cacheWriteTokens)
        assertEquals(1000L, usage.totalInputTokens)
    }

    @Test fun deepSeekUsesItsOwnCountersOnlyOnce() {
        val body = JSONObject(
            """{"prompt_tokens":10000,"prompt_cache_hit_tokens":8000,"prompt_cache_miss_tokens":2000}"""
        )
        val split = chat(body.toString(), "DEEPSEEK")
        assertEquals(8000L, split.cachedInputTokens)
        assertEquals(2000L, split.uncachedInputTokens)
        assertEquals(8000L, chat(body.toString(), "OPENAI_GENERIC").cachedInputTokens)
        assertNull(chat("""{"prompt_tokens":10000,"prompt_cache_miss_tokens":2000}""", "OPENAI_GENERIC").cachedInputTokens)
        assertNull(chat("""{"prompt_tokens":10000,"prompt_cache_hit_tokens":7000,"prompt_cache_miss_tokens":2000}""",
            "OPENAI_GENERIC").cachedInputTokens)
        body.put("prompt_tokens_details", JSONObject().put("cached_tokens", 8000))
        assertEquals(split, chat(body.toString(), "DEEPSEEK"))
        body.remove("prompt_tokens")
        assertEquals(split, chat(body.toString(), "DEEPSEEK"))
    }

    @Test fun deepSeekConflictsInvalidateOnlyTheSplit() {
        for (extra in listOf(
            """"prompt_cache_hit_tokens":7000""",
            """"prompt_cache_miss_tokens":1900""",
            """"prompt_cache_miss_tokens":10001""",
            """"prompt_cache_hit_tokens":-1,"prompt_cache_miss_tokens":2000""",
        )) {
            val split = chat(
                """{"prompt_tokens":10000,"completion_tokens":100,"prompt_tokens_details":{"cached_tokens":8000},$extra}""",
                "DEEPSEEK",
            )
            assertNull(split.cachedInputTokens)
            assertNull(split.uncachedInputTokens)
            assertEquals(10000L, split.totalInputTokens)
            assertEquals(100L, split.outputTokens)
        }
    }

    @Test fun openRouterWriteIsPartOfTotalInBothFormats() {
        val body = """{"prompt_tokens":194,"prompt_tokens_details":{"cached_tokens":10,"cache_write_tokens":100}}"""
        val responses = JSONObject(body.replace("prompt_tokens", "input_tokens"))
        val samples = listOf(
            chat(body, "OPENROUTER"),
            chat(body, "OPENAI"),
            ProviderUsageNormalizer.openAiResponses(responses, providerId = "OPENROUTER")!!,
            ProviderUsageNormalizer.openAiResponses(responses, providerId = "OPENAI_RESPONSES")!!,
        )
        for (usage in samples) {
            assertEquals(194L, usage.totalInputTokens)
            assertEquals(10L, usage.cachedInputTokens)
            assertEquals(100L, usage.cacheWriteTokens)
            assertEquals(84L, usage.uncachedInputTokens)
            assertTrue(usage.cacheWriteSeparateBilling)
        }
        val generic = chat(body, "OPENAI_GENERIC")
        assertEquals(184L, generic.uncachedInputTokens)
        assertFalse(generic.cacheWriteSeparateBilling)
    }

    @Test fun invalidOrPartialDetailsCannotInventAHitOrOrdinaryInput() {
        val invalid = chat(
            """{"prompt_tokens":100,"prompt_tokens_details":{"cached_tokens":40,"cache_write_tokens":80}}""",
            "OPENROUTER",
        )
        assertNull(invalid.cachedInputTokens)
        assertNull(invalid.cacheWriteTokens)
        assertNull(invalid.uncachedInputTokens)
        assertEquals(100L, invalid.totalInputTokens)
        val partial = chat(
            """{"prompt_tokens":100,"prompt_tokens_details":{"cache_write_tokens":0}}""",
            "OPENROUTER",
        )
        assertEquals(0L, partial.cacheWriteTokens)
        assertNull(partial.cachedInputTokens)
        assertNull(partial.uncachedInputTokens)
        assertNull(chat("""{"prompt_tokens":100,"cached_tokens":101}""", "OPENAI").cachedInputTokens)
        assertNull(chat("""{"prompt_tokens":100,"cached_tokens":0.25}""", "OPENAI").cachedInputTokens)
    }

    @Test fun anthropicUsesOnlyRecognizedWriteBucketsAndNeverCountsThemTwice() {
        val fields = JSONObject(
            """{"input_tokens":1000,"cache_read_input_tokens":8000,"cache_creation":{
                "ephemeral_5m_input_tokens":600,"ephemeral_1h_input_tokens":400,"unrelated":9000}}"""
        )
        val split = ProviderUsageNormalizer.anthropic(fields)!!
        assertEquals(1000L, split.cacheWriteTokens)
        assertEquals(10000L, split.totalInputTokens)
        fields.put("cache_creation_input_tokens", 1000)
        assertEquals(split, ProviderUsageNormalizer.anthropic(fields))
        fields.remove("cache_creation_input_tokens")
        fields.getJSONObject("cache_creation").remove("ephemeral_1h_input_tokens")
        val partial = ProviderUsageNormalizer.anthropic(fields)!!
        assertNull(partial.cacheWriteTokens)
        assertNull(partial.totalInputTokens)
    }

    @Test fun partialUpdatesRecomputeTheTotalAndFullResponsesReplaceIt() {
        val start = ProviderUsageNormalizer.anthropic(JSONObject(
            """{"input_tokens":20,"cache_read_input_tokens":80,"cache_creation_input_tokens":10}"""
        ))
        val delta = ProviderUsageNormalizer.anthropic(JSONObject("""{"input_tokens":25,"output_tokens":5}"""))!!
        val updated = ProviderUsageNormalizer.merge(start, delta)
        assertEquals(115L, updated.totalInputTokens)
        assertEquals(5L, updated.outputTokens)
        assertEquals(updated, ProviderUsageNormalizer.merge(updated, delta))
        assertNull(ProviderUsageNormalizer.merge(updated, delta.copy(completeSnapshot = true)).cachedInputTokens)
    }

    @Test fun geminiCountsRemainConsistentAcrossPartialReports() {
        val first = ProviderUsageNormalizer.gemini(JSONObject(
            """{"promptTokenCount":200,"cachedContentTokenCount":150,"candidatesTokenCount":10}"""
        ))
        val last = ProviderUsageNormalizer.gemini(JSONObject(
            """{"promptTokenCount":210,"thoughtsTokenCount":-3}"""
        ))!!
        val combined = ProviderUsageNormalizer.merge(first, last)
        assertEquals(60L, combined.uncachedInputTokens)
        assertEquals(10L, combined.outputTokens)
        assertNull(combined.reasoningTokens)
        val zero = ProviderUsageNormalizer.gemini(JSONObject("""{"thoughtsTokenCount":0}"""))!!
        assertEquals(0L, ProviderUsageNormalizer.merge(combined, zero).reasoningTokens)
    }

    @Test fun geminiIncludesToolInputOnceButValidatesReadsAgainstThePromptOnly() {
        fun usage(json: String) = ProviderUsageNormalizer.gemini(JSONObject(json))!!
        val first = usage("""{"promptTokenCount":1000,"cachedContentTokenCount":600}""")
        val second = usage("""{"toolUsePromptTokenCount":40}""")
        val expected = usage("""{"promptTokenCount":1000,"cachedContentTokenCount":600,"toolUsePromptTokenCount":40}""")
        assertEquals(1040L, expected.totalInputTokens)
        assertEquals(440L, expected.uncachedInputTokens)
        assertEquals(expected, ProviderUsageNormalizer.merge(first, second))
        assertEquals(expected, ProviderUsageNormalizer.merge(second, first))
        assertEquals(expected, ProviderUsageNormalizer.merge(expected, second))
        assertNull(usage("""{"promptTokenCount":1000,"cachedContentTokenCount":1010,"toolUsePromptTokenCount":40}""").cachedInputTokens)
    }

    @Test fun outputOnlySseTailAndRepeatedSnapshotPreserveEarlierInput() {
        val first = ProviderUsageNormalizer.openAiChatCompletions(JSONObject(
            """{"prompt_tokens":1000,"prompt_tokens_details":{"cached_tokens":600,"cache_write_tokens":50}}"""
        ), false, "OPENROUTER")!!
        val tail = ProviderUsageNormalizer.openAiChatCompletions(JSONObject("""{"completion_tokens":70}"""),
            false, "OPENROUTER")!!
        val full = ProviderUsageNormalizer.merge(first, tail)
        assertEquals(350L, full.uncachedInputTokens)
        assertEquals(600L, full.cachedInputTokens)
        assertEquals(50L, full.cacheWriteTokens)
        assertEquals(70L, full.outputTokens)
        assertEquals(full, ProviderUsageNormalizer.merge(full, tail))
        assertNull(ProviderUsageNormalizer.merge(full, tail.copy(completeSnapshot = true)).cachedInputTokens)
    }

    @Test fun billableOutputCountsThinkingOnceAndDistinguishesMissingFromZero() {
        val metadata = JSONObject("""{"promptTokenCount":100,"candidatesTokenCount":20}""")
        val missing = ProviderUsageNormalizer.gemini(metadata)!!
        assertEquals(20L, missing.outputTokens)
        assertNull(missing.billableOutputTokens)
        metadata.put("thoughtsTokenCount", 0)
        assertEquals(20L, ProviderUsageNormalizer.gemini(metadata)!!.billableOutputTokens)
        metadata.put("thoughtsTokenCount", 80)
        assertEquals(100L, ProviderUsageNormalizer.gemini(metadata)!!.billableOutputTokens)
        val chat = chat(
            """{"completion_tokens":100,"completion_tokens_details":{"reasoning_tokens":80}}""",
            "OPENAI",
        )
        assertEquals(80L, chat.reasoningTokens)
        assertEquals(100L, chat.billableOutputTokens)
    }

    @Test fun countersCannotWrapToAFalseHit() {
        val deepSeek = chat(
            """{"prompt_cache_hit_tokens":9223372036854775807,"prompt_cache_miss_tokens":1,"completion_tokens":2}""",
            "DEEPSEEK",
        )
        assertNull(deepSeek.totalInputTokens)
        assertNull(deepSeek.cachedInputTokens)
        assertEquals(2L, deepSeek.outputTokens)
        val claude = ProviderUsageNormalizer.anthropic(JSONObject(
            """{"input_tokens":1,"cache_read_input_tokens":9223372036854775807,"cache_creation_input_tokens":0}"""
        ))!!
        assertNull(claude.totalInputTokens)
    }

    @Test fun sonnetDirectAndManualPricesRemainSeparateFromOtherProviders() {
        val row = TokenUsageModelAggregateRow(
            "ANTHROPIC", "claude-sonnet-4-6", "synthetic", 1L,
            1000L, 1L, 8000L, 1L, 1000L, 1L, 10000L, 1L, 100L, 1L,
        )
        fun estimate(user: ModelPriceSettings?): Double {
            val pricing = TokenPriceResolver.resolve(row.providerModel, user)
            return TokenCostCalculator.currentCost(row, pricing, PricingCurrency.USD, 1.0).knownAmount
        }
        assertEquals(0.01065, estimate(null), 1e-12)
        assertEquals(0.01290, estimate(ModelPriceSettings(cacheWritePricePerMillion = 6.0)), 1e-12)
        assertEquals(0.03150, estimate(ModelPriceSettings(inputPricePerMillion = 3.0)), 1e-12)
        val other = TokenPriceResolver.resolve("ANTHROPIC_GENERIC:claude-sonnet-4-6", null)
        assertEquals(other.inputPricePerMillion, other.cachedInputPricePerMillion, 0.0)
        assertEquals(other.inputPricePerMillion, other.cacheWritePricePerMillion, 0.0)
    }
}
