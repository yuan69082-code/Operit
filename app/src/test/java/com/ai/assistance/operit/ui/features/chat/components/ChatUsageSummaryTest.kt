package com.ai.assistance.operit.ui.features.chat.components

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.llmprovider.OpenAIProvider
import com.ai.assistance.operit.api.chat.llmprovider.SingleApiKeyProvider
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ChatTurnMeter
import com.ai.assistance.operit.data.stats.ChatTurnUsage
import com.ai.assistance.operit.data.stats.ChatUsageEvidence
import com.ai.assistance.operit.data.stats.ChatUsageStep
import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN")
class ChatUsageSummaryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val message = ChatMessage(sender = "ai", inputTokens = 700, outputTokens = 70,
        cachedInputTokens = -1, sentAt = 100)

    @Test fun missingStepCanMoveWithoutChangingTheReportedShareOrWholeTurnBounds() {
        repeat(7) { missing ->
            val steps = List(7) { if (it == missing) ChatUsageStep(400, 0, null, null, true, true)
                else ChatUsageStep(100, 0, 60, null, true, true) }
            val report = context.turnCoverage(ChatTurnUsage(steps)).joinToString()
            for (expected in listOf("6/7", "360 / 600", "60.00%", "36.00%", "76.00%")) {
                assertTrue(report, report.contains(expected))
            }
            val absent = steps.mapIndexed { index, step -> if (index != missing) step else
                step.copy(reportedInput = false, reportedOutput = false, usageReceived = false) }
            val partial = context.turnCoverage(ChatTurnUsage(absent)).joinToString()
            assertTrue(partial.contains("60.00%"))
            assertFalse(partial.contains("36.00%"))
            assertFalse(partial.contains("76.00%"))
        }
    }

    @Test fun oldValuesHaveNoProofAndDeepSearchReportsItsOwnSteps() {
        val legacy = context.turnSummary(message.copy(inputTokens = 300, outputTokens = 30, cachedInputTokens = 119), null)
        assertTrue(legacy.contains("≈330") && legacy.contains("≈300"))
        assertFalse(legacy.contains("%"))
        val steps = listOf(60L, null, 60L).map { ChatUsageStep(100, 10, it, null, true, true) }
        val usage = ChatTurnUsage(steps)
        val details = context.turnCoverage(usage).joinToString()
        for (expected in listOf("2/3", "120 / 200", "60.00%", "40.00%", "73.34%")) {
            assertTrue(details, details.contains(expected))
        }
    }

    @Test fun googleToolInputAndPromptHaveDifferentDenominators() {
        val turn = ChatTurnUsage(listOf(ChatUsageStep(1040, 10, 600, null, true, true, toolInput = 40)))
        assertTrue(context.turnSummary(message.copy(inputTokens = 1040, outputTokens = 10), turn).contains("57.69%"))
        assertTrue(context.turnCoverage(turn).joinToString().contains("60.00%"))
        assertEquals("66.67%", formatCacheHitRate(2, 3, upperBound = true))
    }

    @Test fun unsplitGoogleTotalSurvivesWithoutInventingTheTwoSides(): Unit = runBlocking {
        val meter = ChatTurnMeter()
        val request = meter.begin()
        val usage = ProviderUsageNormalizer.gemini(JSONObject(
            """{"promptTokenCount":1000,"candidatesTokenCount":70,"totalTokenCount":1140}"""
        ))!!
        request.reported(usage, 1)
        request.finalized(1)
        request.finish(3, 7)
        val chat = UUID.randomUUID().toString()
        val record = message.copy(inputTokens = 1000, outputTokens = 70)
        ChatUsageEvidence.save(context, chat, record.sentAt, meter.snapshot())
        val restored = ChatUsageEvidence.read(context, chat, record)!!
        val summary = context.turnSummary(record, restored)
        for (part in listOf("1140", "≥1000", "≥70")) assertTrue(summary, summary.contains(part))
        assertFalse(summary.contains("%") || summary.contains("≈1140"))
        assertEquals(0, restored.readReports)
        assertEquals(-1L, restored.messageCache)
        val combined = ChatTurnUsage(restored.steps + ChatUsageStep(1040, 100, 600, null, true, true))
        val two = context.turnSummary(message.copy(inputTokens = 2040, outputTokens = 170), combined)
        assertTrue(two, two.contains("2280") && two.contains("≥2040") && two.contains("≥170"))
    }

    @Test fun sixToolResultsAndOneMissingCacheReadingSurviveToSummary(): Unit = runBlocking {
        for (streaming in listOf(true, false)) {
            val captured = mutableListOf<JSONObject>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val index = captured.size
                val body = Buffer().also { chain.request().body!!.writeTo(it) }
                captured += JSONObject(body.readUtf8())
                val usage = JSONObject().put("prompt_tokens", if (index == 2) 90000 else 70000)
                    .put("completion_tokens", if (index == 0) 265 else 260)
                if (index != 2) usage.put("prompt_tokens_details",
                    JSONObject().put("cached_tokens", 32000 + 1000 * index))
                val mime = if (streaming) "text/event-stream" else "application/json"
                val reply = if (streaming) {
                    val tail = """{"choices":[],"usage":$usage}"""
                    listOf("""{"choices":[{"delta":{"content":"ok"}}]}""",
                        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""", tail, tail, "[DONE]")
                        .joinToString("") { "data: $it\n\n" }
                } else """{"choices":[{"message":{"content":"ok"}}],"usage":$usage}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").header("Content-Type", mime)
                    .body(reply.toResponseBody(mime.toMediaType())).build()
            }.build()
            val provider = OpenAIProvider("https://example.test/v1/chat/completions",
                SingleApiKeyProvider("synthetic"), "test", client, enableToolCall = true, includeUsageInStream = true)
            val history = mutableListOf(PromptTurn(PromptTurnKind.SYSTEM, "system"), PromptTurn(PromptTurnKind.USER, "test"))
            val meter = ChatTurnMeter()
            repeat(7) { index ->
                val request = meter.begin()
                provider.sendMessage(context, history, stream = streaming,
                    availableTools = listOf(ToolPrompt("synthetic", "test")),
                    onTokensUpdated = { input, _, output -> request.update(input, output) },
                    onUsageReported = { value, attempt -> request.reported(value, attempt) },
                    onUsageFinalized = { request.finalized(it) }, enableRetry = false, recordTokenUsage = false
                ).collect {}
                request.finish(provider.inputTokenCount, provider.outputTokenCount)
                val messages = captured[index].getJSONArray("messages")
                assertEquals(2 + 2 * index, messages.length())
                repeat(index) { pair ->
                    val call = messages.getJSONObject(2 + 2 * pair).getJSONArray("tool_calls").getJSONObject(0)
                    val result = messages.getJSONObject(3 + 2 * pair)
                    assertEquals(call.getString("id"), result.getString("tool_call_id"))
                    assertTrue(result.toString().contains("result-$pair-end"))
                }
                if (index < 6) {
                    history += PromptTurn(PromptTurnKind.ASSISTANT,
                        """<tool name="synthetic"><param name="i">$index</param></tool>""")
                    history += PromptTurn(PromptTurnKind.TOOL_RESULT,
                        """<tool_result name="synthetic"><content>result-$index-end</content></tool_result>""", "synthetic")
                }
            }
            assertEquals(7, captured.size)
            val usage = meter.snapshot()
            val chat = UUID.randomUUID().toString()
            val recorded = message.copy(inputTokens = 510000, outputTokens = 1825)
            ChatUsageEvidence.save(context, chat, recorded.sentAt, usage)
            val stored = ChatUsageEvidence.read(context, chat, recorded)!!
            val label = context.turnSummary(recorded, stored)
            assertTrue(label.contains("511825") && label.contains("≥211000"))
            assertEquals(6, stored.readReports)
            val details = context.turnCoverage(stored).joinToString()
            for (expected in listOf("6/7", "211000 / 420000", "50.23%", "41.37%", "59.02%")) {
                assertTrue(details, details.contains(expected))
            }
            assertFalse(label.contains("%"))
        }
    }

    @Test fun sameTurnReadThroughAndRegeneratedAnswerAreIsolated(): Unit = runBlocking {
        val chat = UUID.randomUUID().toString()
        val partial = ChatTurnUsage(List(7) { ChatUsageStep(100, 10, if (it == 4) null else 60, null, true, true) })
        ChatUsageEvidence.save(context, chat, message.sentAt, partial)
        val copy = ChatUsageEvidence.read(context, chat, message)!!
        val text = context.turnSummary(message, copy)
        assertTrue(text.contains("≥360") && context.turnCoverage(copy).first().contains("6/7"))
        assertFalse(text.contains("%"))
        assertEquals(copy.steps, ChatUsageEvidence.read(context, chat, message.copy(sender = "user"))!!.steps)
        assertNull(ChatUsageEvidence.read(context, "other-$chat", message))
        val next = message.copy(sentAt = 101, selectedVariantIndex = 1)
        assertNull(ChatUsageEvidence.read(context, chat, next))
        assertNull(ChatUsageEvidence.read(context, chat, message.copy(outputTokens = 60)))
        val known = ChatTurnUsage(List(7) { ChatUsageStep(100, 10, 60, 0, true, true) })
        ChatUsageEvidence.save(context, chat, next.sentAt, known)
        val variant = next.copy(cachedInputTokens = 420)
        assertTrue(context.turnSummary(variant, ChatUsageEvidence.read(context, chat, variant)).contains("60.00%"))
        assertEquals(copy.steps, ChatUsageEvidence.read(context, chat, message)!!.steps)
    }

    @Test fun unreportedAndDefaultZeroCannotProduceZeroPercent() {
        val unknown = ChatTurnUsage(listOf(ChatUsageStep(700, 70, null, null, true, true)))
        val confirmed = ChatTurnUsage(listOf(ChatUsageStep(700, 70, 0, null, true, true)))
        val zero = message.copy(cachedInputTokens = 0)
        assertFalse(context.turnSummary(message, unknown).contains("%"))
        assertFalse(context.turnSummary(zero, null).contains("%"))
        assertTrue(context.turnSummary(zero, confirmed).contains("0.00%"))
        val estimated = ChatTurnUsage(listOf(ChatUsageStep(700, 70, 100, 20, false, true)))
        assertFalse(context.turnSummary(message, estimated).contains("%"))
        assertTrue(context.turnSummary(message, estimated).contains("≈700"))
    }
}
