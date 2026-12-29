package com.ai.assistance.operit.api.chat.enhance

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.api.chat.llmprovider.GeminiProvider
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.stats.ChatTurnMeter
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.api.chat.llmprovider.VoiceNoteInput
import com.ai.assistance.operit.util.stream.stream
import org.mockito.Mockito
import com.ai.assistance.operit.api.chat.llmprovider.HttpStatusCodeException
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ModelRoutesTest {
    private val a = RouteTarget("a", "one")
    private val b = RouteTarget("b", "two")
    private val c = RouteTarget("a", "three")
    private class Http(override val statusCode: Int) : IOException(), HttpStatusCodeException

    @Test fun voiceFollowsChatUntilOverriddenAndNeverRebindsChat() {
        val context: Context = RuntimeEnvironment.getApplication()
        val owner = java.util.UUID.randomUUID().toString()
        val store = ModelRoutes(context, owner)
        store.save(RouteUse.COMMON, RouteSetting(RouteMode.CUSTOM, listOf(c)))
        store.save(RouteUse.CHAT, RouteSetting(RouteMode.OFF, emptyList()))
        assertTrue(store.order(RouteUse.VOICE).isEmpty())
        store.save(RouteUse.CHAT, RouteSetting(RouteMode.CUSTOM, listOf(a, b)))
        assertEquals(listOf(a, b), store.order(RouteUse.VOICE))
        store.save(RouteUse.VOICE, RouteSetting(RouteMode.CUSTOM, listOf(b, c)))
        assertEquals(listOf(b, c), ModelRoutes(context, owner).order(RouteUse.VOICE))
        assertEquals(listOf(a, b), store.order(RouteUse.CHAT))
        assertTrue(ModelRoutes(context, owner + "-other").order(RouteUse.VOICE).isEmpty())
        store.save(RouteUse.VOICE, RouteSetting(RouteMode.OFF, emptyList()))
        assertTrue(store.order(RouteUse.VOICE).isEmpty())
    }

    @Test fun originalAudioIsNotReplayedToTheNextChatModel() {
        val marker = com.ai.assistance.operit.util.VoiceCallMessageText.DIRECT
        val media = """<link type="audio" id="one">audio</link> <attachment id="local" filename="voice.wav" type="audio/wav" size="128"></attachment>"""
        assertEquals(marker, VoiceNoteInput.historyText("$marker $media"))
        val transcript = com.ai.assistance.operit.util.VoiceCallMessageText.direct("说好了", false)
        val call = com.ai.assistance.operit.util.VoiceCallMessageText.direct("我在听", true)
        assertEquals(transcript, VoiceNoteInput.historyText("$transcript $media"))
        assertEquals(call, VoiceNoteInput.historyText("$call\n" + media.substringBefore(" <attachment")))
        assertEquals(media, VoiceNoteInput.historyText(media))
        val stored = com.ai.assistance.operit.data.model.ChatMessage(sender = "user", content = "$transcript $media")
        val summary = com.ai.assistance.operit.core.chat.SummaryWindows.source(stored, null, false)
        assertEquals("[用户语音条]\n说好了", summary.content)
        assertEquals("$transcript $media", stored.content)
    }

    @Test fun codexNeverPointsToAMissingAudioSwitch() {
        val codex = ModelConfigData("a", "聊天", apiProviderType = ApiProviderType.OPENAI_CODEX)
        for (enabled in listOf(false, true)) {
            try {
                VoiceNoteInput.requireDirectAudio(codex.copy(enableDirectAudioProcessing = enabled))
                fail()
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("Codex"))
                assertTrue(error.message.orEmpty().contains(VoiceNoteInput.ROUTE_PATH))
                assertFalse(error.message.orEmpty().contains(VoiceNoteInput.ENABLE))
            }
        }
        val audio = ModelConfigData("b", "听音", apiProviderType = ApiProviderType.GOOGLE)
        try {
            VoiceNoteInput.requireDirectAudio(audio)
            fail()
        } catch (error: IllegalStateException) {
            assertTrue(error.message.orEmpty().contains("模型支持音频解析"))
        }
        val enabled = audio.copy(enableDirectAudioProcessing = true)
        assertTrue(VoiceNoteInput.available(enabled.copy(subscriptionChannel = "gemini")))
        assertFalse(VoiceNoteInput.available(enabled.copy(subscriptionChannel = "grok")))
    }

    @Test fun voiceFiltersBeforeOpeningServicesAndPinsExactModels(): Unit = runBlocking {
        val configs = listOf(
            ModelConfigData("codex", "聊天", modelName = "astra", apiProviderType = ApiProviderType.OPENAI_CODEX,
                enableDirectAudioProcessing = true),
            ModelConfigData("off", "关闭", modelName = "off", apiProviderType = ApiProviderType.GOOGLE),
            ModelConfigData("a", "语音", modelName = "one,three", apiProviderType = ApiProviderType.GOOGLE,
                enableDirectAudioProcessing = true),
            ModelConfigData("b", "备用", modelName = "two", apiProviderType = ApiProviderType.GOOGLE,
                enableDirectAudioProcessing = true)
        ).associateBy { it.id }
        val invalid = listOf(RouteTarget("codex", "astra"), RouteTarget("missing", "gone"),
            RouteTarget("a", "removed"), RouteTarget("off", "off"))
        val order = invalid + listOf(a, c, b)
        val selection = VoiceNoteInput.select("r", order, { it == a }) { configs[it] }
        assertEquals(listOf(c, b), selection.targets)
        assertTrue(selection.ordered)
        assertEquals("a", selection.firstId)
        assertEquals(1, selection.firstIndex)
        assertEquals(listOf(a, c, b), VoiceNoteInput.select("r", order, { false }) { configs[it] }.targets)
        for (unavailable in listOf(invalid, order)) {
            try {
                VoiceNoteInput.select("r", unavailable, { true }) { configs[it] }
                fail()
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains(if (unavailable == order) "暂停" else "音频解析"))
            }
        }
    }

    @Test fun retriesThenSkipsRejectedKeyAndRestoresOriginalPriorityAfterCooldown(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val owner = java.util.UUID.randomUUID().toString()
        val store = ModelRoutes(context, owner)
        assertTrue(store.order(RouteUse.CHAT).isEmpty())
        val order = listOf(a, b, c)
        store.save(RouteUse.COMMON, RouteSetting(RouteMode.CUSTOM, order))
        store.save(RouteUse.SUBJECT, RouteSetting(RouteMode.CUSTOM, listOf(c, a)))
        store.save(RouteUse.REPAIR, RouteSetting(RouteMode.OFF, emptyList()))
        val calls = mutableListOf<RouteTarget>()
        val notices = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        suspend fun execute(now: Long) {
            val cfg = ModelRoutes(context, owner)
            RoutePolicy.run(cfg.order(RouteUse.CHAT), { cfg.until(it) <= now }, { target, wait -> cfg.cool(target, now, wait) },
                { false }, { notices.add(it) }, { pauses.add(it) }) { target ->
                calls.add(target)
                if (now == 100L && target == a) throw IOException("outer", Http(503))
                if (now == 100L && target == b) throw Http(401)
            }
        }
        execute(100L)
        assertEquals(listOf(a, a, a, b, c), calls)
        assertEquals(4, notices.size)
        assertEquals(listOf(1000L, 2000L), pauses)
        calls.clear()
        execute(600099L)
        execute(600100L)
        assertEquals(listOf(c, a), calls)
        assertEquals(order, store.order(RouteUse.CHAT))
        assertEquals(listOf(c, a), store.order(RouteUse.SUBJECT))
        assertTrue(store.order(RouteUse.REPAIR).isEmpty())
        assertTrue(ModelRoutes(context, owner + "-other").order(RouteUse.CHAT).isEmpty())
    }

    @Test fun cancellationValidationAndPartialStreamsNeverReplay(): Unit = runBlocking {
        for ((error, emitted) in listOf(CancellationException() to false, Http(400) to false,
            IllegalArgumentException("schema") to false, IOException("partial") to true)) {
            var calls = 0
            try {
                RoutePolicy.run(listOf(a, b), { true }, { _, _ -> fail() }, { emitted }, { fail() }, { fail() }) {
                    calls++
                    throw error
                }
                fail()
            } catch (actual: Exception) {
                assertSame(error, actual)
            }
            assertEquals(1, calls)
        }
        for (code in listOf(401, 402, 403)) {
            assertEquals(RoutePolicy.Decision.NEXT, RoutePolicy.decide(IOException("wrapped", Http(code)), false))
        }
    }

    @Test fun routedStreamDisablesInnerRetriesAndClosesBothLeases(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = ModelRoutes(context, java.util.UUID.randomUUID().toString())
        val sent = mutableListOf<RouteTarget>()
        val closed = mutableListOf<RouteTarget>()
        fun lease(target: RouteTarget): MultiServiceManager.ServiceLease {
            val service = Mockito.mock(AIService::class.java) { call ->
                if (call.method.name == "sendMessage") {
                    assertEquals(false, call.arguments[10])
                    sent.add(target)
                    stream<String> {
                        if (target == a) throw Http(402)
                        emit("成功")
                    }
                } else Mockito.RETURNS_DEFAULTS.answer(call)
            }
            return MultiServiceManager.ServiceLease({ closed.add(target) }, service,
                ModelConfigData(target.configId, "模拟", modelName = target.model), emptyList())
        }
        val service = OrderedModelService(RouteUse.CHAT, store, listOf(a, b), a, lease(a)) { lease(it) }
        val output = StringBuilder()
        try {
            service.sendMessage(context).collect { output.append(it) }
            assertEquals("成功", output.toString())
            assertEquals(listOf(a, b), sent)
            assertEquals(b, service.activeTarget)
        } finally {
            service.closeAll()
        }
        assertEquals(listOf(a, b), closed)
    }

    @Test fun attemptOneOfSecondProviderDoesNotInheritReadOfFailedFirstProvider(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = ModelRoutes(context, java.util.UUID.randomUUID().toString())
        val meter = ChatTurnMeter()
        val step = meter.begin()
        val sent = mutableListOf<RouteTarget>()
        fun lease(target: RouteTarget): MultiServiceManager.ServiceLease {
            val service = Mockito.mock(AIService::class.java) { call ->
                if (call.method.name == "sendMessage") {
                    @Suppress("UNCHECKED_CAST")
                    val report = call.arguments[8] as suspend (ProviderUsageSnapshot, Int) -> Unit
                    @Suppress("UNCHECKED_CAST")
                    val finish = call.arguments[12] as suspend (Int?) -> Unit
                    stream<String> {
                        sent.add(target)
                        if (target == a) {
                            report(ProviderUsageSnapshot(totalInputTokens = 900, cachedInputTokens = 800,
                                source = "synthetic"), 1)
                            throw Http(402)
                        }
                        emit("ok")
                        finish(1)
                    }
                } else Mockito.RETURNS_DEFAULTS.answer(call)
            }
            return MultiServiceManager.ServiceLease({}, service,
                ModelConfigData(target.configId, "test", modelName = target.model), emptyList())
        }
        val service = OrderedModelService(RouteUse.CHAT, store, listOf(a, b), a, lease(a)) { lease(it) }
        try {
            service.sendMessage(context,
                onUsageReported = { usage, attempt -> step.reported(usage, attempt) },
                onUsageFinalized = { step.finalized(it) }
            ).collect {}
            step.finish(100, 5)
            val usage = meter.snapshot()
            assertEquals(listOf(a, b), sent)
            assertEquals(100L, usage.input)
            assertEquals(0, usage.readReports)
            assertEquals(-1L, usage.messageCache)
        } finally {
            service.closeAll()
        }
    }

    @Test fun exhaustedRoutesStopAndDoNotSpinWhileCooling(): Unit = runBlocking {
        val cooling = mutableSetOf<RouteTarget>()
        var calls = 0
        repeat(2) {
            try {
                RoutePolicy.run(listOf(a, b), { it !in cooling }, { target, _ -> cooling.add(target) }, { false }, {}, {}) {
                    calls++
                    throw Http(429)
                }
                fail()
            } catch (_: IllegalStateException) { }
            assertEquals(6, calls)
        }
    }

    @Test fun handoffRetainsOnlyActualRespondersMetadataOnTheNextToolSend(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = ModelRoutes(context, java.util.UUID.randomUUID().toString())
        val previous = ChatMarkupRegex.geminiThoughtSignatureMetaTag("QQ==")
        val current = ChatMarkupRegex.geminiThoughtSignatureMetaTag("Qg==")
        val reasoning = ChatMarkupRegex.openAiResponsesReasoningMetaTag("Qw==")
        val item = ChatMarkupRegex.openAiResponsesOutputItemMetaTag("RA==")
        val callText = """<tool name="read_file"><param name="path">fixture</param></tool>"""
        val sent = mutableListOf<Pair<RouteTarget, List<PromptTurn>>>()
        var estimate: List<PromptTurn>? = null
        fun lease(target: RouteTarget): MultiServiceManager.ServiceLease {
            val service = Mockito.mock(AIService::class.java) { call ->
                @Suppress("UNCHECKED_CAST")
                when (call.method.name) {
                    "calculateInputTokens" -> {
                        estimate = call.arguments[0] as List<PromptTurn>
                        123L
                    }
                    "sendMessage" -> {
                        sent.add(target to (call.arguments[1] as List<PromptTurn>))
                        stream<String> {
                            when {
                                target == a || (target == b && sent.size == 4) -> throw Http(402)
                                target == b && sent.size == 2 -> {
                                    emit("$callText\n$current")
                                    emit(reasoning)
                                    emit(item)
                                }
                                else -> emit("ok")
                            }
                        }
                    }
                    else -> Mockito.RETURNS_DEFAULTS.answer(call)
                }
            }
            return MultiServiceManager.ServiceLease({}, service,
                ModelConfigData(target.configId, "模拟", modelName = target.model), emptyList())
        }
        val service = OrderedModelService(RouteUse.CHAT, store, listOf(a, b, c), a, lease(a)) { lease(it) }
        try {
            val base = listOf(PromptTurn(PromptTurnKind.ASSISTANT, "prior\n$previous"))
            val reply = StringBuilder()
            service.sendMessage(context, base).collect { reply.append(it) }
            val result = PromptTurn(PromptTurnKind.TOOL_RESULT, "receipt-1", "read_file")
            val next = base + PromptTurn(PromptTurnKind.ASSISTANT, reply.toString()) + result
            assertEquals(123L, service.calculateInputTokens(next))
            service.sendMessage(context, next).collect {}
            service.sendMessage(context, next).collect {}
            assertEquals(listOf(a, b, b, b, c), sent.map { it.first })
            assertEquals(base, sent[0].second)
            assertEquals("prior", sent[1].second.single().content)
            assertEquals(estimate, sent[2].second)
            assertEquals(listOf("prior", "$callText\n$current$reasoning$item", "receipt-1"),
                sent[2].second.map { it.content })
            assertEquals(listOf("prior", callText, "receipt-1"), sent.last().second.map { it.content })
            assertSame(result, sent.last().second.last())
        } finally { service.closeAll() }
    }

    @Test fun cancellationInterruptsServerWaitAndLongCooldownCannotWrap(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = ModelRoutes(context, java.util.UUID.randomUUID().toString())
        store.cool(c, 100L, 720_000L)
        assertEquals(720_100L, store.until(c))
        store.cool(c, 100L, Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, store.until(c))
        var count = 0
        val delegate = Mockito.mock(AIService::class.java) { call ->
            if (call.method.name == "sendMessage") stream<String> {
                count++
                throw GeminiProvider.HttpStatusException("limited", 429, 90_000L)
            } else Mockito.RETURNS_DEFAULTS.answer(call)
        }
        val lease = MultiServiceManager.ServiceLease({}, delegate, ModelConfigData("a", "模拟", modelName = a.model), emptyList())
        val service = OrderedModelService(RouteUse.CHAT, store, listOf(a, b), a, lease) { error("unexpected switch") }
        try {
            withTimeout(3_000L) {
                service.sendMessage(context, onNonFatalError = { service.cancelStreaming() }).collect {}
            }
            fail()
        } catch (cancelled: CancellationException) {
            assertFalse(cancelled is kotlinx.coroutines.TimeoutCancellationException)
            assertEquals(1, count)
            assertEquals(0L, store.until(a))
        } finally { service.closeAll() }
    }
}
