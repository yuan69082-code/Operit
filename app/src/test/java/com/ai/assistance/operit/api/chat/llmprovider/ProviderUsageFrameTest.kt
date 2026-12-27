package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.JvmAppLogRule
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ProviderUsageFrameTest {
    @get:Rule val appLog = JvmAppLogRule()

    private val context = mock<Context>().also {
        whenever(it.applicationContext).thenReturn(it)
        whenever(it.getString(any<Int>())).thenReturn("synthetic")
        whenever(it.getString(any<Int>(), any())).thenReturn("synthetic")
    }
    private val history = listOf(PromptTurn(PromptTurnKind.USER, "test"))
    private val endpoint = "https://example.test/v1"
    private val keys = SingleApiKeyProvider("test-key")

    private fun client(vararg bodies: String): OkHttpClient {
        val remaining = bodies.iterator()
        return OkHttpClient.Builder().addInterceptor { chain ->
            val mime = "text/event-stream"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Type", mime)
                .body(remaining.next().toResponseBody(mime.toMediaType())).build()
        }.build()
    }

    @Test fun geminiCompactTrailingUsageAndTerminatorRespectFrameBoundaries() = runTest {
        val answer = """{"candidates":[{"content":{"parts":[{"text":"okay"}]},"finishReason":"STOP"}]}"""
        val usage = """{"usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":30,"candidatesTokenCount":8,"thoughtsTokenCount":2}}"""
        val wire = "data: $answer\n\ndata:$usage\n\ndata:$usage\n\ndata:[DONE]\n\ndata: ${usage.replace(":30", ":0")}\n\n"
        for (type in listOf(ApiProviderType.GOOGLE, ApiProviderType.VERTEX_AI, ApiProviderType.GEMINI_GENERIC)) {
            val provider = GeminiProvider(endpoint, keys, "gemini-test", client(wire), providerType = type)
            val reports = mutableListOf<ProviderUsageSnapshot>()
            val finals = mutableListOf<Int?>()
            val text = StringBuilder()
            provider.sendMessage(
                context, history, stream = true, enableRetry = false, recordTokenUsage = false,
                onUsageReported = { usage, _ -> reports += usage },
                onUsageFinalized = { finals += it },
            ).collect { text.append(it) }
            assertEquals("okay", text.toString())
            assertEquals(listOf(1), finals)
            assertEquals(2, reports.size)
            val final = ProviderUsageNormalizer.merge(reports.first(), reports.last())
            assertEquals(30L, final.cachedInputTokens)
            assertEquals(100L, provider.inputTokenCount)
            assertEquals(30L, provider.cachedInputTokenCount)
            assertEquals(10L, provider.outputTokenCount)
        }
    }

    @Test fun outputOnlyFinalFrameKeepsEarlierChatInputAndReadExactlyOnce() = runTest {
        val prompt = """{"choices":[],"usage":{"prompt_tokens":1000,"prompt_cache_hit_tokens":600}}"""
        val answer = """{"choices":[{"delta":{"content":"okay"},"finish_reason":"stop"}]}"""
        val tail = """{"choices":[],"usage":{"completion_tokens":70}}"""
        val wire = listOf(prompt, answer, tail, tail, "[DONE]").joinToString("") { "data: $it\n\n" }
        val provider = OpenAIProvider(endpoint, keys, "test", client(wire))
        provider.sendMessage(context, history, stream = true, enableRetry = false, recordTokenUsage = false).collect {}
        assertEquals(1000L, provider.inputTokenCount)
        assertEquals(600L, provider.cachedInputTokenCount)
        assertEquals(70L, provider.outputTokenCount)
    }

    @Test fun incompatibleSplitFragmentsCannotAppearInLiveOrSuccessfulUsage() = runTest {
        val first = """{"choices":[{"delta":{"content":"ok"}}],"usage":{"prompt_tokens":100,"cached_tokens":60}}"""
        val end = """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"completion_tokens":70}}"""
        val frames = listOf(
            """{"choices":[],"usage":{"prompt_cache_miss_tokens":70}}""",
            """{"choices":[],"usage":{"prompt_tokens_details":{"cache_write_tokens":120}}}""",
        )
        for ((index, conflict) in frames.withIndex()) for (reverse in listOf(true, false)) {
            val reports = if (reverse) listOf(conflict, first, first) else listOf(first, conflict, conflict)
            val wire = (reports + listOf(end, "[DONE]")).joinToString("") { "data: $it\n\n" }
            val provider = if (index == 0) DeepseekProvider(endpoint, keys, "test", client(wire))
                else OpenRouterProvider(endpoint, keys, "test", client(wire))
            var snapshot: ProviderUsageSnapshot? = null
            val final = mutableListOf<Int?>()
            provider.sendMessage(context, history, stream = true, enableRetry = false, recordTokenUsage = false,
                onUsageReported = { value, _ -> snapshot = ProviderUsageNormalizer.merge(snapshot, value) },
                onUsageFinalized = { final += it }).collect {}
            assertEquals(listOf(1), final)
            assertEquals(100L, provider.inputTokenCount)
            assertEquals(-1L, provider.cachedInputTokenCount)
            assertEquals(100L, snapshot?.totalInputTokens)
            assertEquals(70L, snapshot?.billableOutputTokens)
            assertNull(snapshot?.cachedInputTokens)
            assertNull(snapshot?.uncachedInputTokens)
            assertNull(snapshot?.cacheWriteTokens)
        }
    }

    @Test fun googleAndVertexDeriveOnlyTheUnambiguousToolRemainder() = runTest {
        val response = """{"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}],
            "usageMetadata":{"promptTokenCount":1000,"cachedContentTokenCount":600,"candidatesTokenCount":70,
            "thoughtsTokenCount":30,"totalTokenCount":1140}}""".replace("\n", "")
        for (stream in listOf(true, false)) for (type in listOf(ApiProviderType.GOOGLE, ApiProviderType.VERTEX_AI)) {
            val wire = if (stream) "data:$response\n\ndata:[DONE]\n\n" else response
            val provider = GeminiProvider(endpoint, keys, "test", client(wire), providerType = type)
            var reported: ProviderUsageSnapshot? = null
            provider.sendMessage(context, history, stream = stream, enableRetry = false, recordTokenUsage = false,
                onUsageReported = { usage, _ -> reported = ProviderUsageNormalizer.merge(reported, usage) }).collect {}
            assertEquals(1040L, provider.inputTokenCount)
            assertEquals(600L, provider.cachedInputTokenCount)
            assertEquals(100L, provider.outputTokenCount)
            assertEquals(40L, reported?.toolUsePromptTokens)
        }
    }

    @Test fun failedChatAttemptCannotSeedTheReplacementOrNextRequest() = runTest {
        val usage = """{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":30}}}"""
        val answer = """{"choices":[{"delta":{"content":"okay"},"finish_reason":"stop"}]}"""
        val response = "data: $answer\n\ndata: [DONE]\n\n"
        val provider = OpenAIProvider(
            endpoint, keys, "gpt-test",
            client("data: $usage\n\n", response, "data: $answer\n\ndata: $usage\n\ndata: [DONE]\n\n", response),
        )
        val reports = mutableListOf<Int>()
        val finals = mutableListOf<Int?>()
        provider.sendMessage(
            context, history, stream = true, enableRetry = true, recordTokenUsage = false,
            onUsageReported = { _, attempt -> reports += attempt },
            onUsageFinalized = { finals += it },
        ).collect {}
        assertEquals(listOf(1), reports)
        assertEquals(listOf(2), finals)
        assertEquals(-1L, provider.cachedInputTokenCount)
        assertEquals(1L, provider.outputTokenCount)

        provider.sendMessage(context, history, stream = true, enableRetry = false, recordTokenUsage = false).collect {}
        assertEquals(30L, provider.cachedInputTokenCount)
        val cachePreviews = mutableListOf<Long>()
        provider.sendMessage(
            context, history, stream = true, enableRetry = false, recordTokenUsage = false,
            onTokensUpdated = { _, cached, _ -> cachePreviews += cached },
        ).collect {}
        assertTrue(cachePreviews.isNotEmpty() && cachePreviews.all { it == -1L })
    }
}
