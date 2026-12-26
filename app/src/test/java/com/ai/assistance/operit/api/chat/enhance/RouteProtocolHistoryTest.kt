package com.ai.assistance.operit.api.chat.enhance

import com.ai.assistance.operit.api.chat.llmprovider.ClaudeProvider
import com.ai.assistance.operit.api.chat.llmprovider.GeminiProvider
import com.ai.assistance.operit.api.chat.llmprovider.OpenAIProvider
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.util.ChatMarkupRegex
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RouteProtocolHistoryTest {
    private val a = RouteTarget("a", "same-model")
    private val b = RouteTarget("b", "same-model")
    private val c = RouteTarget("b", "other-model")

    @Test fun freshPrimaryAfterCooldownIsolatesCompletedRepliesAndKeepsTheCurrentLoop() {
        val tag = ChatMarkupRegex.openAiResponsesReasoningMetaTag("Qg==")
        val prior = PromptTurn(PromptTurnKind.ASSISTANT, "prior\n$tag", metadata = mapOf(
            PromptTurn.SOURCE_PROVIDER_METADATA_KEY to ApiProviderType.OPENAI_RESPONSES.name,
            PromptTurn.SOURCE_MODEL_METADATA_KEY to a.model
        ))
        val foreign = prior.copy(kind = PromptTurnKind.TOOL_CALL, metadata = prior.metadata +
            (PromptTurn.SOURCE_MODEL_METADATA_KEY to c.model))
        val current = PromptTurn(PromptTurnKind.TOOL_CALL, "current\n$tag")
        val receipt = PromptTurn(PromptTurnKind.TOOL_RESULT, "receipt")
        val history = listOf(prior, foreign, PromptTurn(PromptTurnKind.USER, "next"), current, receipt)
        fun project(second: RouteTarget) =
            RouteProtocolHistory(a, listOf(a, second), ApiProviderType.OPENAI_RESPONSES).project(history)
        assertEquals(listOf(prior.content, "prior", "next", current.content, "receipt"), project(c).map { it.content })
        val ambiguous = project(b)
        assertEquals("prior", ambiguous.first().content)
        assertSame(current, ambiguous[3])
        assertSame(receipt, ambiguous.last())
        assertEquals("prior\n$tag", history[1].content)
    }

    @Test fun initiallyCoolingRouteRetainsOnlyUnambiguousSameSourceHistory() {
        val signature = ChatMarkupRegex.geminiThoughtSignatureMetaTag("Qg==")
        val previous = PromptTurn(PromptTurnKind.ASSISTANT, "prior\n$signature", metadata = mapOf(
            PromptTurn.SOURCE_PROVIDER_METADATA_KEY to ApiProviderType.GOOGLE.name,
            PromptTurn.SOURCE_MODEL_METADATA_KEY to b.model
        ))
        val unknown = previous.copy(metadata = emptyMap())
        val otherProvider = previous.copy(metadata = previous.metadata +
            (PromptTurn.SOURCE_PROVIDER_METADATA_KEY to ApiProviderType.OPENAI_CODEX.name))
        val otherModel = previous.copy(metadata = previous.metadata +
            (PromptTurn.SOURCE_MODEL_METADATA_KEY to c.model))
        val initial = listOf(previous, unknown, otherProvider, otherModel)
        val protocol = RouteProtocolHistory(b, listOf(c, b), ApiProviderType.GOOGLE)
        assertEquals(listOf(previous.content, "prior", "prior", "prior"), protocol.project(initial).map { it.content })
        protocol.select(c)
        protocol.select(b)
        assertEquals("prior", protocol.project(listOf(previous)).single().content)
        val ambiguous = RouteProtocolHistory(b, listOf(a, b), ApiProviderType.GOOGLE)
        assertEquals("prior", ambiguous.project(listOf(previous)).single().content)
    }

    @Test fun onlySuccessfulSameLeaseTagsFollowTheToolExchangeAfterHandoff() {
        val old = ChatMarkupRegex.geminiThoughtSignatureMetaTag("QQ==")
        val signature = ChatMarkupRegex.geminiThoughtSignatureMetaTag("Qg==")
        val reasoning = ChatMarkupRegex.openAiResponsesReasoningMetaTag("Qg==")
        val item = ChatMarkupRegex.openAiResponsesOutputItemMetaTag("CQ==")
        val call = """<tool name="read_file"><param name="path">mock.txt</param></tool>"""
        val result = PromptTurn(PromptTurnKind.TOOL_RESULT, "receipt-1", "read_file", mapOf("id" to 1))
        val initial = listOf(PromptTurn(PromptTurnKind.ASSISTANT, "prior\n$old"), result)
        val protocol = RouteProtocolHistory(a)
        assertSame(initial, protocol.project(initial))
        protocol.select(b)
        assertEquals("prior", protocol.project(initial).first().content)
        val receipt = checkNotNull(protocol.beginReply())
        receipt.observe("$call\n$signature")
        receipt.observe(reasoning)
        receipt.observe(item)
        val fromB = PromptTurn(PromptTurnKind.TOOL_CALL, "$call\n$signature\n$reasoning\n$item")
        assertEquals(call, protocol.project(listOf(fromB)).single().content)
        receipt.commit()
        protocol.select(b)
        // Previous turns may have moved after compression. The original source order is untouched.
        val shifted = listOf(PromptTurn(PromptTurnKind.SUMMARY, "short"), initial.first(), fromB, result)
        val resumed = protocol.project(shifted)
        assertEquals("prior", resumed[1].content)
        assertEquals(fromB, resumed[2])
        assertSame(result, resumed.last())
        assertEquals("prior\n$old", shifted[1].content)
        protocol.select(c)
        assertEquals(listOf("short", "prior", call, "receipt-1"), protocol.project(shifted).map { it.content })
    }

    @Test fun foreignOrUnconfirmedTagsNeverBecomeReplayableByPositionOrPayloadAlone() {
        val protocol = RouteProtocolHistory(a)
        protocol.select(b)
        val reasoning = ChatMarkupRegex.openAiResponsesReasoningMetaTag("Q".repeat(64 * 1024))
        val unrelated = """<meta provider="custom">keep</meta>"""
        val foreign = ChatMarkupRegex.openAiResponsesOutputItemMetaTag("Q".repeat(64 * 1024))
        checkNotNull(protocol.beginReply()).observe(foreign) // interrupted
        checkNotNull(protocol.beginReply()).apply { observe(reasoning); commit() }
        val projected = protocol.project(listOf(
            PromptTurn(PromptTurnKind.ASSISTANT, "$unrelated$foreign$reasoning"),
            PromptTurn(PromptTurnKind.USER, "input$reasoning"),
            PromptTurn(PromptTurnKind.TOOL_RESULT, "result$reasoning")
        ))
        assertEquals(listOf("$unrelated$reasoning", "input", "result"), projected.map { it.content })
    }

    @Test fun blockedPromptDoesNotCoolRetryOrSendToAnotherRoute(): Unit = runBlocking {
        val rejection = GeminiProvider.PromptBlockedException("blocked")
        for (error in listOf(rejection, IOException("wrapper", rejection))) {
            val calls = mutableListOf<RouteTarget>()
            try {
                RoutePolicy.run(listOf(a, b), { true }, { _, _ -> fail() }, { false }, { fail() }, { fail() }) {
                    calls.add(it)
                    throw error
                }
                fail()
            } catch (failure: IOException) {
                assertSame(error, failure)
            }
            assertEquals(listOf(a), calls)
        }
    }

    @Test fun retryAfterIsAFloorAndTheFinalLimitSurvivesTheNextRoute(): Unit = runBlocking {
        val calls = mutableListOf<RouteTarget>()
        val waits = mutableListOf<Long>()
        val cooled = mutableListOf<Pair<RouteTarget, Long>>()
        RoutePolicy.run(listOf(a, b), { true }, { route, wait -> cooled.add(route to wait) },
            { false }, {}, { waits.add(it) }) { route ->
            calls.add(route)
            if (route == a) throw IOException("wrapped", GeminiProvider.HttpStatusException(
                "rate limited", 429, listOf(45_000L, 100L, 720_000L)[calls.lastIndex]))
        }
        assertEquals(listOf(a, a, a, b), calls)
        assertEquals(listOf(45_000L, 2_000L), waits)
        assertEquals(listOf(a to 720_000L), cooled)
    }

    @Test fun compatibleProvidersUseTheSame429PolicyAndIgnoreUnrelatedHeaders(): Unit = runBlocking {
        val errors = listOf(
            GeminiProvider.HttpStatusException("limited", 429, retryAfterMs = 9_000L),
            OpenAIProvider.HttpStatusException("limited", 429, retryAfterMs = 9_000L),
            ClaudeProvider.HttpStatusException("limited", 429, retryAfterMs = 9_000L)
        )
        for (error in errors) {
            val waits = mutableListOf<Long>()
            var count = 0
            RoutePolicy.run(listOf(a), { true }, { _, _ -> fail() }, { false }, {}, { waits.add(it) }) {
                when (++count) {
                    1 -> throw IOException("outer", error)
                    2 -> throw OpenAIProvider.HttpStatusException("temporary", 503, retryAfterMs = 10_000L)
                    else -> Unit
                }
            }
            assertEquals(listOf(9_000L, 2_000L), waits)
        }
    }

    @Test fun cancelledWaitDoesNotRetryOrAdvanceTheRoute(): Unit = runBlocking {
        val calls = mutableListOf<RouteTarget>()
        val cancel = CancellationException("cancel")
        try {
            RoutePolicy.run(listOf(a, b), { true }, { _, _ -> fail() }, { false }, {}, { throw cancel }) {
                calls.add(it)
                throw GeminiProvider.HttpStatusException("rate limited", 429, 90_000L)
            }
            fail()
        } catch (failure: CancellationException) {
            assertSame(cancel, failure)
        }
        assertEquals(listOf(a), calls)
    }
}
