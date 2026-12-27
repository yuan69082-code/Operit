package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.JvmAppLogRule
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ClaudeCompatibleResponseTest {
    @get:Rule val appLog = JvmAppLogRule()

    private val context = mock<Context>().also {
        whenever(it.applicationContext).thenReturn(it)
        whenever(it.getString(any<Int>())).thenReturn("synthetic")
        whenever(it.getString(any<Int>(), any())).thenReturn("synthetic")
    }
    private val first = """{"choices":[{"delta":{"content":"hi"}}],"usage":{"prompt_tokens":1000,"prompt_tokens_details":{"cached_tokens":600}}}"""
    private val tail = """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"completion_tokens":70}}"""
    private val call = """{"choices":[{"delta":{"content":null,"tool_calls":[{"index":0,"type":"function","function":{"name":"use_package","arguments":"{\"package_name\":\"sample\"}"}}]},"finish_reason":"tool_calls"}]}"""

    private fun sse(vararg frames: String) = frames.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private class Result {
        var requests = 0
        var usage: ProviderUsageSnapshot? = null
        val finals = mutableListOf<Int?>()
        val text = StringBuilder()
        lateinit var provider: ClaudeProvider
    }

    private suspend fun read(
        body: String, stream: Boolean = true, tools: Boolean = true, result: Result = Result(),
    ): Result {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            result.requests++
            val mime = if (body.startsWith("{")) "application/json" else "text/event-stream"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Type", mime)
                .body(body.toResponseBody(mime.toMediaType())).build()
        }.build()
        val provider = ClaudeProvider("https://example.test/v1", SingleApiKeyProvider("test-key"), "test",
            client, providerType = ApiProviderType.ANTHROPIC_GENERIC, enableToolCall = tools)
        result.provider = provider
        provider.sendMessage(context, listOf(PromptTurn(PromptTurnKind.USER, "test")),
            stream = stream, enableRetry = false, recordTokenUsage = false,
            onUsageReported = { usage, _ -> result.usage = ProviderUsageNormalizer.merge(result.usage, usage) },
            onUsageFinalized = { result.finals += it },
        ).collect { result.text.append(it) }
        assertEquals(1, result.requests)
        assertEquals(listOf(1), result.finals)
        return result
    }

    @Test fun compatibleSseJsonLinesAndBufferedLinesKeepInputAcrossOutputOnlyTail() = runTest {
        val lines = "$first\n$tail\n$tail"
        for (wire in listOf(sse(first, tail, tail), lines, ": keepalive\n$lines\n")) {
            val result = read(wire)
            assertEquals("hi", result.text.toString())
            val usage = requireNotNull(result.usage)
            assertEquals(1000L, usage.totalInputTokens)
            assertEquals(600L, usage.cachedInputTokens)
            assertEquals(70L, usage.billableOutputTokens)
            assertEquals(1000L, result.provider.inputTokenCount)
            assertEquals(600L, result.provider.cachedInputTokenCount)
            assertEquals(70L, result.provider.outputTokenCount)
        }
    }

    @Test fun toolOnlyMessageAndStreamProduceOneUsableCall() = runTest {
        val message = call.replace("delta", "message")
        for ((wire, stream) in listOf(sse(call) to true, "$call\n$tail" to true, call to true,
                ": keepalive\n$call\n" to true, message to false, message to true)) {
            val text = read(wire, stream).text.toString()
            val match = ChatMarkupRegex.toolCallPattern.findAll(text).single()
            assertEquals("use_package", match.groupValues[2])
            assertTrue(match.groupValues[3].contains("""<param name="package_name">sample</param>"""))
            assertEquals(match.value, text.trim())
        }
    }

    @Test fun interleavedArgumentFragmentsKeepTheirIndicesAndDoNotChangeFinalUsage() = runTest {
        val start = """{"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"name":"other","arguments":"{"}},{"index":0,"function":{"name":"use_package","arguments":"{\"package_name\":\"sa"}}]}}]}"""
        val end = """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"mple\"}"}},{"index":1,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}"""
        val result = read(sse(first, start, end, tail))
        val calls = ChatMarkupRegex.toolCallPattern.findAll(result.text).toList()
        assertEquals(listOf("use_package", "other"), calls.map { it.groupValues[2] })
        assertTrue(calls.first().groupValues[3].contains("sample"))
        assertFalse(calls.last().groupValues[3].contains("sample"))
        assertEquals(70L, result.provider.outputTokenCount)
        assertEquals(600L, result.provider.cachedInputTokenCount)
    }

    @Test fun incompleteDisabledOrBrokenCallsNeverBecomeExecutableOrFinalizeEmpty() = runTest {
        val partial = call.substringBefore(""","finish_reason"""") + "}]}"
        val broken = call.replace("""sample\"}""", """sample""")
        val truncated = call.replace(""""finish_reason":"tool_calls"""", """"finish_reason":"length"""")
        for ((wire, enabled) in listOf("data: $partial\n\n" to true, partial to true, sse(broken) to true,
                sse(truncated) to true, sse(call) to false)) {
            val result = Result()
            val failure = runCatching { read(wire, tools = enabled, result = result) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1, result.requests)
            assertTrue(result.text.isEmpty())
            assertTrue(result.finals.isEmpty())
        }
        assertEquals("hi", read(sse(first, call), tools = false).text.toString())
    }

    @Test fun onlyEquivalentOfficialClaudeTargetsReserveAnAutomaticSlot() {
        val official = listOf("https://api.anthropic.com", "https://api.anthropic.com:443/v1/messages",
            "HTTPS://API.ANTHROPIC.COM:443/v1", "https://api.anthropic.com/v1/messages/")
        val unknown = listOf("http://api.anthropic.com", "https://api.anthropic.com:444",
            "https://api.anthropic.com.relay.test", "https://api.anthropic.com/v1/Messages",
            "https://other@api.anthropic.com/v1/messages", "https://api.anthropic.com/v1/messages?via=relay")
        for (type in listOf(ApiProviderType.ANTHROPIC, ApiProviderType.ANTHROPIC_GENERIC)) {
            for (url in official + unknown) {
                val request = JSONObject("""{"cache_control":{"type":"ephemeral"},"tools":[{}],"system":[{"type":"text","text":"fixed"}],"messages":[{"content":[{"type":"text","text":"history"}]},{"content":[{"type":"text","text":"current"}]}]}""")
                val tools = request.getJSONArray("tools")
                val system = request.getJSONArray("system")
                val messages = request.getJSONArray("messages")
                val root = request.getJSONObject("cache_control")
                assertEquals(4, ClaudeCacheBreakpoints.place(tools, system, messages, 1) { JSONObject(root.toString()) })
                val original = request.toString()
                ClaudeCacheBreakpoints.reconcileNative(request, type, url, tools, system, messages)
                assertSame(root, request.getJSONObject("cache_control"))
                if (url in official) {
                    assertEquals("$type $url", 4, Regex("cache_control").findAll(request.toString()).count())
                    assertFalse(messages.getJSONObject(1).getJSONArray("content").getJSONObject(0).has("cache_control"))
                } else {
                    assertEquals(original, request.toString())
                }
            }
        }
    }
}
