package com.ai.assistance.operit.data.stats

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UsageFragmentConsistencyTest {
    private fun chat(provider: String, body: String) =
        ProviderUsageNormalizer.openAiChatCompletions(JSONObject(body), false, provider)!!
    private fun google(json: String) = ProviderUsageNormalizer.gemini(JSONObject(json))!!
    private fun combine(vararg frames: ProviderUsageSnapshot) = frames.reduce(ProviderUsageNormalizer::merge)

    @Test fun hitAndMissMustStillMatchAfterMergingInEitherOrder() {
        for (id in listOf("DEEPSEEK", "SILICONFLOW")) {
            val hit = chat(id, """{"prompt_tokens":100,"prompt_cache_hit_tokens":60}""")
            val miss = chat(id, """{"prompt_cache_miss_tokens":70}""")
            val output = chat(id, """{"completion_tokens":20}""")
            for (usage in listOf(combine(hit, miss), combine(miss, hit), combine(hit, miss, miss, hit))) {
                val result = combine(usage, output)
                assertEquals(100L, result.totalInputTokens)
                assertEquals(20L, result.outputTokens)
                assertNull(result.cachedInputTokens)
                assertNull(result.uncachedInputTokens)
                val corrected = combine(result, chat(id, """{"prompt_cache_miss_tokens":40}"""))
                assertEquals(60L, corrected.cachedInputTokens)
                assertEquals(40L, corrected.uncachedInputTokens)
            }
        }
    }

    @Test fun aWriteCannotExceedTheUncachedRemainder() {
        val read = chat("OPENROUTER", """{"prompt_tokens":100,"prompt_tokens_details":{"cached_tokens":40}}""")
        fun write(n: Int) = chat("OPENROUTER", """{"prompt_tokens_details":{"cache_write_tokens":$n}}""")
        for (n in listOf(61, 120)) {
            val write = write(n)
            for (merged in listOf(combine(read, write), combine(write, read), combine(read, write, write, read))) {
                assertEquals(100L, merged.totalInputTokens)
                assertTrue(merged.cacheWriteSeparateBilling)
                assertNull(merged.cachedInputTokens)
                assertNull(merged.cacheWriteTokens)
                assertNull(merged.uncachedInputTokens)
                val corrected = combine(merged, write(60))
                assertEquals(60L, corrected.cacheWriteTokens)
                assertEquals(40L, corrected.cachedInputTokens)
                assertEquals(0L, corrected.uncachedInputTokens)
            }
        }
    }

    @Test fun googleTotalOnlySuppliesTheUniqueRemainder() {
        val usage = google("""{"promptTokenCount":1000,"cachedContentTokenCount":600,
            "candidatesTokenCount":70,"thoughtsTokenCount":30,"totalTokenCount":1140}""")
        assertEquals(1040L, usage.totalInputTokens)
        assertEquals(440L, usage.uncachedInputTokens)
        assertEquals(40L, usage.toolUsePromptTokens)
        assertEquals(100L, usage.billableOutputTokens)
        val noExtra = google("""{"promptTokenCount":1000,"candidatesTokenCount":70,"totalTokenCount":1070}""")
        assertEquals(70L, noExtra.billableOutputTokens)
        val ambiguous = google("""{"promptTokenCount":1000,"cachedContentTokenCount":600,"candidatesTokenCount":70,"totalTokenCount":1140}""")
        assertEquals(600L, ambiguous.cachedInputTokens)
        assertEquals(1140L, ambiguous.unsplitTotal)
        assertNull(ambiguous.totalInputTokens)
        assertNull(ambiguous.billableOutputTokens)
        val tools = google("""{"toolUsePromptTokenCount":40}""")
        for (result in listOf(combine(ambiguous, tools), combine(tools, ambiguous), combine(ambiguous, tools, tools))) {
            assertEquals(1040L, result.totalInputTokens)
            assertEquals(100L, result.billableOutputTokens)
            assertNull(result.unsplitTotal)
        }
    }

    @Test fun googleTotalMayArriveBeforeTheOtherCountersOrBeInconsistent() {
        val details = google("""{"promptTokenCount":1000,"cachedContentTokenCount":600,
            "candidatesTokenCount":70,"thoughtsTokenCount":30}""")
        val total = google("""{"totalTokenCount":1140}""")
        assertTrue(total.hasKnownFields())
        assertEquals(1140L, total.unsplitTotal)
        for (usage in listOf(combine(details, total), combine(total, details), combine(total, details, total))) {
            assertEquals(1040L, usage.totalInputTokens)
            assertEquals(100L, usage.billableOutputTokens)
        }
        val conflict = combine(details, google("""{"totalTokenCount":1050}"""))
        assertNull(conflict.totalInputTokens)
        assertNull(conflict.billableOutputTokens)
        assertNull(conflict.unsplitTotal)
        val mismatch = combine(details, total, google("""{"toolUsePromptTokenCount":80}"""))
        assertNull(mismatch.totalInputTokens)
        assertNull(mismatch.billableOutputTokens)
        assertNull(mismatch.unsplitTotal)
    }

    @Test fun unsplitTotalRequiresConsistentEvidenceWithoutOverflow() {
        for (json in listOf(
            """{"candidatesTokenCount":80,"totalTokenCount":70}""",
            """{"promptTokenCount":1000,"thoughtsTokenCount":100,"totalTokenCount":1050}""",
            """{"promptTokenCount":1000,"toolUsePromptTokenCount":-1,"totalTokenCount":1140}""",
            """{"promptTokenCount":9223372036854775807,"candidatesTokenCount":5,"totalTokenCount":9223372036854775807}"""
        )) assertNull(google(json).unsplitTotal)
        assertNull(ProviderUsageNormalizer.gemini(JSONObject()))
    }
}
