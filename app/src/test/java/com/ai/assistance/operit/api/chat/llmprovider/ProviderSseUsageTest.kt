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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ProviderSseUsageTest {
    @get:Rule val appLog = JvmAppLogRule()

    private val context = mock<Context>().also {
        whenever(it.applicationContext).thenReturn(it)
        whenever(it.getString(any<Int>())).thenReturn("synthetic")
        whenever(it.getString(any<Int>(), any())).thenReturn("synthetic")
    }

    @Test fun bracesAndEscapesInTextDoNotCloseTheOuterObject() {
        val frames = SseJsonFrames()
        val text = """quoted " } ] \ {"""
        val first = """{"delta":${JSONObject().put("text", text)},"usage":{"""
        assertNull(frames.accept("event: message"))
        assertNull(frames.accept("data: $first"))
        assertNull(frames.accept(": keep-alive"))
        assertNull(frames.accept("id: 42"))
        assertNull(frames.accept("data"))
        val last = """"cached_tokens":600}}"""
        val joined = frames.accept("data:$last")
        assertEquals("$first\n\n$last", joined)
        assertEquals(text, JSONObject(joined!!).getJSONObject("delta").getString("text"))
    }

    @Test fun blankLineDropsUnclosedJsonWithoutSeedingAnotherEvent() {
        val frames = SseJsonFrames()
        assertNull(frames.accept("data: {\"usage\":"))
        assertNull(frames.accept(""))
        assertNull(frames.accept("data: {\"cached_tokens\":600}}"))
        assertEquals("{}", frames.accept("data:{}"))
        assertEquals("{}", frames.accept("data: {}"))
        assertNull(frames.accept("data: {"))
        assertEquals("[DONE]", frames.accept("data:[DONE]"))
    }

    @Test fun multilineUsageSurvivesAllNativeReadersWithoutExtraRequests() = runTest {
        val chat = """{"choices":[],"usage":{"prompt_tokens":1000,"prompt_tokens_details":{"cached_tokens":600}}}"""
        val response = """{"type":"response.completed","response":{"usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":600}}}}"""
        val claude = """{"type":"message_start","message":{"usage":{"input_tokens":300,"cache_creation_input_tokens":100,"cache_read_input_tokens":600}}}"""
        val gemini = """{"usageMetadata":{"promptTokenCount":1000,"cachedContentTokenCount":600}}"""
        val answer = """{"candidates":[{"content":{"parts":[{"text":"okay"}]},"finishReason":"STOP"}]}"""
        val keys = SingleApiKeyProvider("test-key")
        val endpoint = "https://example.test/v1"
        for ((type, sample) in listOf(
            ApiProviderType.OPENAI to chat,
            ApiProviderType.OPENAI_RESPONSES to response,
            ApiProviderType.ANTHROPIC to claude,
            ApiProviderType.GOOGLE to gemini,
            ApiProviderType.VERTEX_AI to gemini,
        )) {
            val frame = "data: " + sample.replace(":600", ":\r\n: keep-alive\r\ndata:600") + "\r\n\r\n"
            val wire = when (type) {
                ApiProviderType.OPENAI -> frame + "data:[DONE]\n\n"
                ApiProviderType.ANTHROPIC -> frame + "data:{\"type\":\"message_stop\"}\n\n"
                ApiProviderType.OPENAI_RESPONSES -> frame
                else -> "data: $answer\n\n$frame"
            }
            var sends = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                sends++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").header("Content-Type", "text/event-stream")
                    .body(wire.toResponseBody("text/event-stream".toMediaType())).build()
            }.build()
            val provider: AIService = when (type) {
                ApiProviderType.OPENAI -> OpenAIProvider(endpoint, keys, "test", client)
                ApiProviderType.OPENAI_RESPONSES -> OpenAIResponsesProvider(endpoint, keys, "test", client)
                ApiProviderType.ANTHROPIC -> ClaudeProvider(endpoint, keys, "test", client)
                else -> GeminiProvider(endpoint, keys, "test", client, providerType = type)
            }
            var usage: ProviderUsageSnapshot? = null
            val finals = mutableListOf<Int?>()
            provider.sendMessage(
                context, listOf(PromptTurn(PromptTurnKind.USER, "test")),
                stream = true, enableRetry = false, recordTokenUsage = false,
                onUsageReported = { value, _ -> usage = ProviderUsageNormalizer.merge(usage, value) },
                onUsageFinalized = { finals += it },
            ).collect {}
            assertEquals(type.name, 1, sends)
            assertEquals(type.name, listOf(1), finals)
            assertEquals(type.name, 1000L, usage?.totalInputTokens)
            assertEquals(type.name, 600L, usage?.cachedInputTokens)
            assertEquals(type.name, 600L, provider.cachedInputTokenCount)
        }
    }
}
