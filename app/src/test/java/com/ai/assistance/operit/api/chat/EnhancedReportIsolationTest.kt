package com.ai.assistance.operit.api.chat

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ConversationService
import com.ai.assistance.operit.api.chat.enhance.MultiServiceManager
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.api.chat.llmprovider.GeminiProvider
import com.ai.assistance.operit.api.chat.llmprovider.SingleApiKeyProvider
import com.ai.assistance.operit.api.chat.llmprovider.TokenTrackingAIService
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.companion.*
import com.ai.assistance.operit.core.tasks.TaskBoard
import com.ai.assistance.operit.core.tools.*
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.WaifuPreferences
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.services.core.MessageProcessingDelegate
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.util.stream.*
import com.ai.assistance.operit.util.streamnative.NativeMarkdownSplitter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Real EnhancedAIService.sendMessage, shared stream, message-reader boundary, tool executor
 * and persisted state/results. Provider output is simulated; prompt preparation uses the real
 * subject composer in place of unrelated vision/system-prompt work. No external requests. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EnhancedReportIsolationTest {
    // A blocked JVM/fixture must fail with evidence rather than holding a release runner
    // indefinitely. This does not retry or waive any production-path assertion.
    @get:Rule val timeout = Timeout.builder().withTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .withLookingForStuckThread(true).build()
    @OptIn(ExperimentalCoroutinesApi::class)
    @Before fun mainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    @After fun restoreMainDispatcher() { Dispatchers.resetMain() }
    internal class Fixture(val app: Context) {
        lateinit var role: String
        lateinit var chat: String
        lateinit var service: EnhancedAIService
        lateinit var handler: AIToolHandler
        var calls = 0
        var repairCalls = 0
        var repairLease: MultiServiceManager.ServiceLease? = null
        var executions = 0
        val providerCancellations = AtomicInteger()
        var onProviderCancellation: () -> Unit = {}
        var wake = false
        @Volatile var inputEstimate = 100L
        val requestInputEstimates = CopyOnWriteArrayList<Long>()
        val frames = CopyOnWriteArrayList<InternalStateFrame>()
        var output: suspend StreamCollector<String>.(Int, InternalStateFrame) -> Unit = { _, f -> emit("下一条正常回复。" + report(f)) }
        var requestStream: ((List<PromptTurn>, Int) -> Stream<String>)? = null
        // Never let an unexpected request loop in the mock until the worker runs out of heap.
        var repairOutput: (List<PromptTurn>, Int) -> String = { _, attempt ->
            assertEquals("Empty repair response must end this attempt", 1, attempt)
            ""
        }
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val warnings = CopyOnWriteArrayList<String>()
        val host = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> uncaught.add(e) })
        private val previousUncaughtHandler = Thread.getDefaultUncaughtExceptionHandler()
        private var messageManagerJob: Job? = null

        suspend fun init() {
            ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
            CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
            role = CharacterCardManager.getInstance(app).createCharacterCard(CharacterCard("", "回报隔离"))
            val h = ChatHistory(title = "正常入口", messages = emptyList(), characterCardId = role)
            ChatHistoryManager.getInstance(app).saveChatHistory(h); chat = h.id
            InternalStateStore(app).configure(role, true)
            com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences(app)
            handler = AIToolHandler.getInstance(app)
            handler.registerDefaultTools(); registerAllTools(handler, app)
            handler.getToolPermissionSystem().saveMasterSwitch(PermissionLevel.ALLOW)
            handler.getToolPermissionSystem().saveToolPermission("sleep", PermissionLevel.ALLOW)
            CharacterCardManager.getInstance(app).setToolSelected(role, "builtin", "sleep", true)
            service = EnhancedAIService.getChatInstance(app, chat)
            val initScope = field("initScope") as CoroutineScope
            initScope.coroutineContext[Job]!!.cancelAndJoin()
            val provider = Mockito.mock(AIService::class.java) { call -> when (call.method.name) {
                "getProviderModel" -> "OPENAI:simulated"
                "calculateInputTokens" -> inputEstimate
                "cancelStreaming" -> { providerCancellations.incrementAndGet(); onProviderCancellation(); null }
                "sendMessage" -> {
                    @Suppress("UNCHECKED_CAST")
                    val history = call.arguments[1] as List<PromptTurn>
                    if (history.firstOrNull()?.content?.let {
                        it.startsWith("这是本轮内部状态纠错。") || it.startsWith("这是本轮状态报告的补交，")
                    } == true) {
                        assertEquals(emptyList<ToolPrompt>(), call.arguments[5])
                        val repair = repairOutput(history, ++repairCalls)
                        return@mock stream<String> { emit(repair) }
                    }
                    val frame = requireNotNull(CurrentRequestContext.internalStateFrame(history))
                    frames.add(frame)
                    requestInputEstimates.add(inputEstimate)
                    val index = ++calls
                    val suppliedStream = requestStream
                    if (suppliedStream != null) {
                        suppliedStream(history, index)
                    } else {
                        // Real native providers expose a separate revision channel. The old
                        // fixture skipped that collector entirely, including its failure path.
                        revisableOutput(index, frame)
                    }
                }
                else -> Mockito.RETURNS_DEFAULTS.answer(call)
            } }
            val model = ModelConfigData("simulated", "本地模拟", enableToolCall = false)
            // The saved crash crosses TrackingRevisableStream before EnhancedAIService.
            // Exercise the production wrapper and its start/finish/cancellation lifecycle.
            val trackedProvider = TokenTrackingAIService(provider, app, model.id)
            val manager = Mockito.mock(MultiServiceManager::class.java) { call -> when (call.method.name) {
                "acquireServiceForFunction", "acquireServiceForConfig" -> MultiServiceManager.ServiceLease({}, trackedProvider, model, emptyList())
                "getServiceForFunction", "getServiceForConfig" -> trackedProvider
                "getModelConfigForFunction", "getModelConfigForConfig" -> model
                "getModelParametersForFunction", "getModelParametersForConfig" -> emptyList<ModelParameter<*>>()
                // Normal user turns query these suspend Boolean methods before preparing
                // history. Mockito sees Object and returns null unless explicitly stubbed.
                "hasImageRecognitionConfigured", "hasAudioRecognitionConfigured", "hasVideoRecognitionConfigured" -> false
                else -> if (call.method.name.startsWith("acquireRoute") &&
                    call.arguments.firstOrNull() == com.ai.assistance.operit.api.chat.enhance.RouteUse.REPAIR)
                    repairLease else Mockito.RETURNS_DEFAULTS.answer(call)
            } }
            val realComposer = field("conversationService") as ConversationService
            val composer = Mockito.mock(ConversationService::class.java) { call -> when (call.method.name) {
                "prepareConversationHistory" -> runBlocking {
                    val input = call.arguments[1] as String
                    CurrentRequestContext.stage(listOf(PromptTurn(PromptTurnKind.USER, input)),
                        InnerStructureContext.prepare(app, role, chat, true, wake = wake, input = input))
                }
                "normalizeConversationHistoryForModel" -> {
                    // Tool continuation must retain the actual request frame and privacy
                    // projection, not Mockito's empty-list default for an unstubbed method.
                    @Suppress("UNCHECKED_CAST")
                    realComposer.normalizeConversationHistoryForModel(call.arguments[0] as List<PromptTurn>, call.arguments[1] as String?)
                }
                else -> Mockito.RETURNS_DEFAULTS.answer(call)
            } }
            set("multiServiceManager", manager); set("conversationService", composer); set("isServiceManagerInitialized", true)
            handler.registerTool("sleep", executor = { _: AITool -> executions++; ToolResult("sleep", true, StringResultData("本地实际回执")) })
            // AIMessageManager and toolProcessingScope are independent of host. Observe the
            // same JVM boundary as the app's crash handler, not just our owning test scope.
            Thread.setDefaultUncaughtExceptionHandler { _, failure -> uncaught.add(failure) }
        }
        private fun field(name: String): Any = EnhancedAIService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)
        private fun set(name: String, value: Any) { EnhancedAIService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value) }
        fun failureDiagnostics(): String {
            val loggedFailures = listOf("EnhancedAIService", "MessageProcessingDelegate", "AIMessageManager")
                .flatMap { tag -> ShadowLog.getLogsForTag(tag).mapNotNull { item ->
                    item.throwable?.let { "$tag: ${item.msg}\n${it.stackTraceToString()}" }
                } }
            return "providerCalls=$calls; uncaught=${uncaught.map { it.stackTraceToString() }}\n" +
                loggedFailures.joinToString("\n")
        }
        fun revisableOutput(index: Int, frame: InternalStateFrame): Stream<String> {
            val events = MutableSharedStream<TextStreamEvent>(replay = Int.MAX_VALUE)
            return stream<String> {
                events.emit(TextStreamEvent(TextStreamEventType.SAVEPOINT, "response:$index"))
                output(index, frame)
            }.withEventChannel(events)
        }
        fun savedReport(frame: InternalStateFrame): JSONObject? =
            CompanionStore(app).archivedStateRow("internal-state:$role", "semantic_reports", frame.id)
                ?: InternalStateEngine.rows(InternalStateStore(app).read(role), "semantic_reports").firstOrNull { it.getString("frame_id") == frame.id }
        suspend fun send(): Pair<String, Throwable?> {
            val ref = ActivityNotes.begin(app, role, chat, "request:${calls + 1}", if (wake) "background" else "normal_input")
            try {
                val response = service.sendMessage(EnhancedAIService.SendMessageOptions(message = "继续", chatId = chat,
                    roleCardId = role, activityId = ref.id, isSubTask = true, enableMemoryAutoUpdate = false,
                    disableWarning = true, onNonFatalError = { warnings.add(it) })).shareRevisable(host, replay = Int.MAX_VALUE, propagateCompletionCause = false)
                val text = StringBuilder()
                val error = withTimeout(30_000) { MessageProcessingDelegate.collectResponseReaders {
                    val observer = launch { response.collect { /* UI text-only observer */ } }
                    val revisions = launch { (response as TextStreamEventCarrier).eventChannel.collect { } }
                    try {
                        response.collect { text.append(it) }
                        observer.join()
                        // Match the production owning consumer: cancellation in a child launch
                        // alone does not cancel its parent or classify the send as interrupted.
                        MessageProcessingDelegate.requireSuccessfulResponse(response)
                    } finally {
                        revisions.cancelAndJoin()
                    }
                } }
                // Same owning consumer contract as a failed/partial UI message: confirmed
                // text remains, no successful timestamp is invented, no automatic resend.
                val saved = MessageProcessingDelegate.completeInterruptedMessage(ChatMessage(sender = "ai", contentStream = response),
                    text.toString(), null, if (error == null) System.currentTimeMillis() else 0)
                ChatHistoryManager.getInstance(app).addMessage(chat, saved)
                assertEquals(text.toString(), ChatHistoryManager.getInstance(app).loadChatMessages(chat).last().content)
                return text.toString() to error
            } finally { ActivityNotes.release(ref) }
        }
        suspend fun close() {
            try {
                host.coroutineContext[Job]!!.cancelAndJoin()
                (field("toolProcessingScope") as CoroutineScope).coroutineContext[Job]!!.cancelAndJoin()
                // Shared revision collectors outlive the response text. Stop only this
                // fixture's manager children so later scenarios keep the singleton usable.
                messageManagerJob?.children?.toList()?.forEach { it.cancelAndJoin() }
                EnhancedAIService.releaseChatInstance(chat)
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousUncaughtHandler)
            }
        }
        suspend fun delegate(
            errors: MutableList<String>,
            completed: AtomicInteger,
            hasUserMessageOverride: (suspend (String) -> Boolean)? = null,
        ): MessageProcessingDelegate {
            AIMessageManager.initialize(app)
            messageManagerJob = (AIMessageManager::class.java.getDeclaredField("scope")
                .apply { isAccessible = true }.get(null) as CoroutineScope).coroutineContext[Job]
            ModelConfigManager(app).saveModelConfig(ModelConfigData("simulated", "本地模拟", enableToolCall = false))
            WaifuPreferences.getInstance(app).saveEnableWaifuMode(false)
            val history = ChatHistoryManager.getInstance(app)
            // A pre-existing user turn prevents an unrelated asynchronous title request.
            history.addMessage(chat, ChatMessage(sender = "user", content = "上一条消息", timestamp = 1L))
            return MessageProcessingDelegate(
                context = app,
                coroutineScope = host,
                getEnhancedAiService = { service },
                getFullChatHistory = { history.loadChatMessages(it) },
                getRuntimeChatHistory = { history.loadChatMessages(it) },
                hasUserMessage = hasUserMessageOverride ?: { id -> history.loadChatMessages(id).any { it.sender == "user" } },
                // Match ChatHistoryDelegate's persisted upsert contract: the consumer
                // sends later revisions of the same user/stream message, not new rows.
                persistMessage = { id, message, write -> history.updateMessage(id, message, write) },
                saveCurrentChat = {},
                showErrorMessage = { errors.add(it) },
                updateChatTitle = { _, _ -> fail("Existing conversations must not generate a title") },
                getChatTitle = { "正常入口" },
                onTurnComplete = { _, _, _, _ -> completed.incrementAndGet(); Unit },
                onTokenLimitExceeded = { _, _, _, _ -> fail("Summary is disabled for this fixture") },
                getIsAutoReadEnabled = { false },
                speakMessageHandler = { _, _ -> fail("Speech is disabled, but its native reader must still run") },
            )
        }
        suspend fun sendThroughDelegate(
            delegate: MessageProcessingDelegate,
            phase: String,
            maxTokens: Int = 131_072,
            turnOptions: ChatTurnOptions = ChatTurnOptions(notifyReply = false, disableWarning = true),
            input: String = "继续",
        ) {
            delegate.sendUserMessage(
                chatId = chat,
                roleCardId = role,
                messageTextOverride = input,
                prebuiltMessageContent = input,
                chatModelConfigIdOverride = "simulated",
                maxTokens = maxTokens,
                tokenUsageThreshold = 0.9,
                enableMemoryAutoUpdate = false,
                enableSummary = false,
                turnOptions = turnOptions,
            )
            // This production gate joins the actual send job, including persistence and
            // runtime cleanup, instead of treating stream closure as a completed turn.
            try {
                withTimeout(30_000) { delegate.withSummaryAfterTurn(chat) {} }
            } catch (timeout: TimeoutCancellationException) {
                throw AssertionError("$phase: delegate did not finish; " +
                    "loading=${delegate.isChatLoading(chat)}, state=${delegate.inputProcessingStateByChatId.value[chat]}, " +
                    failureDiagnostics(), timeout)
            }
        }
        companion object {
            fun report(f: InternalStateFrame) = "<operit_state_report>" + JSONObject().put("frame_id", f.id)
                .put("updates", JSONArray()).put("create", JSONArray()) + "</operit_state_report>"
        }
    }

    @Test fun onlyLocalCompletedReplyCanSupplyAnUnscheduledPrivateDecision(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            val errors = CopyOnWriteArrayList<String>()
            val completed = AtomicInteger()
            val delegate = f.delegate(errors, completed)
            val history = ChatHistoryManager.getInstance(f.app)
            val board = TaskBoard(f.app, "role:${f.role}", false)
            // A completed row inserted outside the local send path (import or sync)
            // must not register a decision on this device.
            val previous = System.currentTimeMillis() - 10_000L
            history.addMessage(f.chat, ChatMessage(sender = "user", content = "这本书怎么样？",
                timestamp = previous, sentAt = previous))
            history.addMessage(f.chat, ChatMessage(sender = "ai", content = "我决定今晚读完这本书。",
                timestamp = previous + 1L, sentAt = previous, completedAt = previous + 2L))
            assertTrue(board.list().isEmpty())

            val statement = "我决定今晚把这两段分别听一遍，找出差别。"
            f.output = { _, frame -> emit(statement + Fixture.report(frame)) }
            f.sendThroughDelegate(delegate, "private decision", input = "这两段音乐有区别吗？")
            val evidence = "errors=$errors\n${f.failureDiagnostics()}"
            assertEquals(evidence, 1, f.calls)
            assertEquals(evidence, 1, completed.get())
            val saved = history.loadChatMessages(f.chat).single { it.sender == "ai" && it.content.contains(statement) }
            val tasks = board.list()
            assertEquals(evidence, 1, tasks.size)
            val task = board.get(tasks.single().getString("id"))
            assertEquals("open", task.getString("status"))
            assertFalse(task.has("dispatch"))
            val source = task.getJSONObject("chat_capture")
            assertEquals(f.chat, source.getString("chat"))
            assertEquals(saved.timestamp, source.getLong("at"))
            assertTrue(source.getString("quote").contains("找出差别"))
            assertFalse(source.getString("quote").contains("operit_state_report"))
        } finally { f.close() }
    }

    @Test fun receivedInputAndLifeReportCrossRealStreamDelegateAndNextRequest(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            InternalStateStore(f.app).materialBudget(f.role, f.chat, 16384)
            val errors = CopyOnWriteArrayList<String>()
            val completed = AtomicInteger()
            val delegate = f.delegate(errors, completed)
            val inbox = SubjectMessageInbox(f.app)
            val accepted = inbox.accept(f.role, f.chat, "accepted-input", "继续", emptyList())
            f.output = { _, frame ->
                val body = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
                    .put("rest", JSONObject().put("expected_version", 0).put("state", "resting").put("mode", "sleep")
                        .put("until", System.currentTimeMillis() + 3_600_000).put("meaning", "我选择休息后再继续")
                        .put("evidence", JSONArray().put(frame.eventIds.last())))
                    .put("life", JSONArray().put(JSONObject().put("kind", "experience").put("id", "new-understanding")
                        .put("expected_version", 0).put("text", "先查看已有进展，再考虑新的投入。")
                        .put("scope", "这次接续").put("uncertainty", "其他情境尚不确定").put("status", "considering")
                        .put("evidence", JSONArray().put(frame.eventIds.last()))))
                emit("我先休息一会儿。<operit_state_report>$body</operit_state_report>")
            }
            f.sendThroughDelegate(delegate, "received life choice", turnOptions = ChatTurnOptions(
                subjectInboxId = "accepted-input", subjectInputTimestamp = accepted.getLong("timestamp"),
                notifyReply = false, disableWarning = true))
            assertFalse(delegate.isChatLoading(f.chat))
            assertEquals("completed", inbox.read(f.role, "accepted-input").getString("status"))
            assertEquals("sleep", SubjectLife(f.app).rest(f.role)!!.getJSONObject("content").getString("mode"))
            val actualMessages = ChatHistoryManager.getInstance(f.app).loadChatMessages(f.chat)
            assertEquals(1, actualMessages.count { it.timestamp == accepted.getLong("timestamp") })
            assertTrue(actualMessages.any { it.content.contains("我先休息一会儿") })
            val due = SubjectLife(f.app).rest(f.role)!!.getJSONObject("content").getLong("until")
            val wake = SubjectLife(f.app).next(f.role, f.chat, due)!!
            f.wake = true
            f.output = { _, frame ->
                val wakeReport = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
                    .put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
                        .put("meaning", "按原安排接上之前的事情").put("evidence", JSONArray().put(frame.eventIds.last())))
                emit("<companion_quiet/><operit_state_report>$wakeReport</operit_state_report>")
            }
            f.sendThroughDelegate(delegate, "chosen end arrangement", input = wake.text,
                turnOptions = ChatTurnOptions(proactiveWake = true, persistTurn = false, notifyReply = false, disableWarning = true))
            assertEquals("awake", SubjectLife(f.app).rest(f.role)!!.getJSONObject("content").getString("state"))
            f.wake = false
            f.output = { _, frame ->
                assertTrue(frame.materialSources.values.any { it.contains("先查看已有进展") })
                emit("这次接着看原来的进展。" + Fixture.report(frame))
            }
            f.sendThroughDelegate(delegate, "next real input")
            assertEquals(3, f.calls)
            assertTrue(f.uncaught.toString(), f.uncaught.isEmpty())
            assertTrue(errors.toString(), errors.isEmpty())
        } finally { f.close() }
    }

    @Test fun acceptedInputWithCompletedToolIsNotOfferedAsBlindRetryAfterContinuationFailure(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            val errors = CopyOnWriteArrayList<String>()
            val delegate = f.delegate(errors, AtomicInteger())
            val inbox = SubjectMessageInbox(f.app)
            val accepted = inbox.accept(f.role, f.chat, "tool-input", "继续", emptyList())
            f.output = { index, frame ->
                if (index == 1) emit(Fixture.report(frame) + "<tool name=\"sleep\"><param name=\"duration_ms\">0</param></tool>")
                else error("controlled failure after the persisted tool result")
            }
            f.sendThroughDelegate(delegate, "tool then failed continuation", turnOptions = ChatTurnOptions(
                subjectInboxId = "tool-input", subjectInputTimestamp = accepted.getLong("timestamp"),
                notifyReply = false, disableWarning = true))
            assertEquals("unknown", inbox.read(f.role, "tool-input").getString("status"))
            assertNull(inbox.next(f.role))
            assertEquals(2, f.calls)
            assertFalse(delegate.isChatLoading(f.chat))
            assertTrue(f.uncaught.toString(), f.uncaught.isEmpty())
            val facts = SubjectActions.read(f.app, f.role, f.chat, null, 0).getJSONArray("items")
            assertEquals(1, facts.length())
            assertEquals("completed", facts.getJSONObject(0).getString("status"))
            f.output = { _, frame -> emit("新的消息仍可以继续。" + Fixture.report(frame)) }
            f.sendThroughDelegate(delegate, "subsequent input remains available")
            assertEquals(3, f.calls)
            assertFalse(delegate.isChatLoading(f.chat))
        } finally { f.close() }
    }

    @Test fun invalidStateFieldIsReportedSafelyAndSuppliedToTheNextNormalRequest(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            f.output = { _, frame ->
                val body = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
                    .put("foundation", JSONArray().put(JSONObject().put("id", "foundation:drive:expression")
                        .put("expected_version", 0).put("value", "not-a-number")
                        .put("reason", "private-description-must-not-be-logged")
                        .put("evidence", JSONArray().put(frame.eventIds.first()))))
                emit("正文可以正常保存。<operit_state_report>$body</operit_state_report>")
            }
            val first = f.send()
            assertNull(first.second)
            assertTrue(first.first.contains("正文可以正常保存"))
            assertFalse(first.first.contains("operit_state_report"))
            assertNull(f.savedReport(f.frames.last()))
            assertTrue(f.warnings.any { it.contains("ISR_FINITE_NUMBER") && it.contains("foundation[0].value") })
            assertFalse(f.warnings.any { it.contains("private-description-must-not-be-logged") })
            f.output = { _, frame -> emit("下一条仍然可用。" + Fixture.report(frame)) }
            val second = f.send()
            assertNull(second.second)
            assertTrue(second.first.contains("下一条仍然可用"))
            assertTrue(f.frames.last().materialText.contains("foundation[0].value"))
            assertNotNull(f.savedReport(f.frames.last()))
            assertEquals(2, f.calls)
            assertEquals(1, f.repairCalls)
            assertEquals(0, f.executions)
            assertTrue(f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun malformedEpisodeAndMissingCategoryAreRepairedBeforeTheOriginalTurnEnds(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            lateinit var appraisal: JSONObject
            f.output = { _, frame ->
                appraisal = JSONObject().put("id", "episode-current-turn").put("expected_version", 0)
                    .put("category_ref", "personal-curiosity").put("intensity", 0.6)
                    .put("importance", "值得留意").put("long_term_impact", "影响以后怎么探索")
                    .put("understanding", "这次实际体验").put("reason", "这次确实开始考虑")
                    .put("attention", "foreground").put("status", "unresolved").put("basis", "input")
                    .put("evidence", JSONArray().put(frame.eventIds.first()))
                val body = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
                    .put("episodes", JSONObject().put("appraise", JSONArray().put(appraisal)))
                emit("原本的正文。<operit_state_report>$body</operit_state_report>")
            }
            f.repairOutput = { history, attempt ->
                val instruction = history.last().content
                val correction = if (attempt == 1) {
                    assertTrue(instruction.contains("ISR_EXPECTED_ARRAY"))
                    JSONObject().put("episodes", JSONArray().put(JSONObject(appraisal.toString()).put("op", "appraise")))
                } else {
                    assertEquals(2, attempt)
                    assertTrue(instruction.contains("ISR_UNKNOWN_CATEGORY"))
                    assertTrue(instruction.contains("foundation:drive:exploration"))
                    assertTrue(instruction.contains("time_rule"))
                    JSONObject().put("category_ref", "personal-curiosity").put("category_definition", JSONObject()
                        .put("id", "personal-curiosity").put("family", "drive").put("kind", "寻找线索")
                        .put("description", "想在真实经历里寻找线索").put("direction", "寻找线索")
                        .put("status", "active").put("time_rule", JSONObject().put("curve", "hold")))
                }
                "<operit_state_report>$correction</operit_state_report>"
            }
            val (body, failure) = f.send()
            assertNull(failure)
            assertEquals("原本的正文。", body.trim())
            assertEquals(1, f.calls)
            assertEquals(2, f.repairCalls)
            assertEquals(0, f.executions)
            assertTrue(f.warnings.isEmpty())
            assertNotNull(f.savedReport(f.frames.single()))
            val states = InternalStateStore(f.app)
            val event = states.inspectCategory(f.role, f.chat, "episode", "episode-current-turn", 0).getJSONObject("item")
            assertEquals("personal-curiosity", event.getString("parent"))
            assertEquals("hold", event.getJSONObject("category_time_rule").getString("curve"))
            assertEquals("drive", InnerStructure.record(states.read(f.role), "personal-curiosity")!!
                .getJSONObject("content").getString("family"))

            f.output = { _, frame ->
                val nextEvent = JSONObject(appraisal.toString()).put("op", "appraise")
                    .put("id", "reused-category-event").put("category_ref", "unavailable")
                    .put("evidence", JSONArray().put(frame.eventIds.first()))
                val body = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
                    .put("episodes", JSONArray().put(nextEvent))
                emit("第二段正文。<operit_state_report>$body</operit_state_report>")
            }
            f.repairOutput = { history, _ ->
                assertTrue(history.last().content.contains("personal-curiosity"))
                """<operit_state_report>{"category_ref":"foundation:drive:exploration"}</operit_state_report>"""
            }
            val (nextBody, nextFailure) = f.send()
            assertNull(nextFailure)
            assertEquals("第二段正文。", nextBody.trim())
            assertEquals(3, f.repairCalls)
            assertEquals("foundation:drive:exploration", states.inspectCategory(f.role, f.chat, "episode",
                "reused-category-event", 0).getJSONObject("item").getString("parent"))
        } finally { f.close() }
    }

    @Test fun cancellationReachesChatAndFunctionProvidersBeforeReturning(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            for (functionCall in listOf(false, true)) {
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                f.onProviderCancellation = { cancelled.complete(Unit) }
                f.output = { _, _ ->
                    started.complete(Unit)
                    cancelled.await()
                    throw CancellationException("simulated provider cancellation")
                }
                val request = launch {
                    if (functionCall) {
                        // The simulated provider requires a real request frame. A preview
                        // (persist=false) intentionally has none and fails before streaming.
                        val history = CurrentRequestContext.stage(
                            listOf(PromptTurn(PromptTurnKind.USER, "function cancellation")),
                            InnerStructureContext.prepare(f.app, f.role, f.chat, persist = true,
                                input = "function cancellation"))
                        assertNotNull("Function cancellation fixture must reach the provider with a request frame",
                            CurrentRequestContext.internalStateFrame(history))
                        f.service.callFunctionModel(FunctionType.SUMMARY, history)
                    } else {
                        f.send()
                    }
                }
                try {
                    withTimeout(30_000) { started.await() }
                    val before = f.providerCancellations.get()
                    f.service.cancelConversation()
                    assertEquals("Cancellation must not be queued behind a future turn", before + 1, f.providerCancellations.get())
                    withTimeout(30_000) { request.join() }
                } finally { request.cancelAndJoin() }
            }
            assertTrue(f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun cancellingDuringPrivateRepairReachesTheIndependentLeaseAndReleasesIt(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val cancellations = AtomicInteger()
        try {
            f.output = { _, _ -> emit("已发出的正文。<operit_state_report>{") }
            val repair = Mockito.mock(AIService::class.java) { call -> when (call.method.name) {
                "getProviderModel" -> "OPENAI:private"
                "sendMessage" -> stream<String> {
                    started.complete(Unit)
                    cancelled.await()
                    throw CancellationException("private repair cancelled")
                }
                "cancelStreaming" -> { cancellations.incrementAndGet(); cancelled.complete(Unit); null }
                else -> Mockito.RETURNS_DEFAULTS.answer(call)
            } }
            f.repairLease = MultiServiceManager.ServiceLease({ released.complete(Unit) },
                repair, ModelConfigData("private", "独立纠错"), emptyList())
            val request = launch { f.send() }
            try {
                withTimeout(30_000) { started.await() }
                f.service.cancelConversation()
                assertEquals(1, cancellations.get())
                withTimeout(30_000) { released.await(); request.join() }
                f.service.cancelConversation()
                assertEquals(1, cancellations.get())
                assertNull(f.savedReport(f.frames.last()))
                assertEquals(1, f.calls)
                assertEquals(0, f.executions)
            } finally { cancelled.complete(Unit); request.cancelAndJoin() }
        } finally { f.close() }
    }

    @Test fun subtaskFailureDoesNotReplaceForegroundInputState(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            val foreground = InputProcessingState.Receiving("foreground response")
            f.service.setInputProcessingState(foreground)
            f.output = { _, _ -> throw java.io.IOException("simulated background transport failure") }

            val (_, error) = f.send()

            assertNotNull("The subtask must remain a failed turn", error)
            assertEquals("A background failure has no foreground UI ownership", foreground, f.service.inputProcessingState.value)
            assertTrue(f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun finalReportsAfterProseAndBackgroundControlsCommitWithoutAnotherModelCall(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            for (wake in listOf(false, true)) {
                f.wake = wake
                f.output = { _, frame -> emit(if (wake) "<companion_note>私人随记</companion_note><activity_note>这次留下的随记。</activity_note><companion_quiet/>" + Fixture.report(frame)
                    else "正文在前。" + Fixture.report(frame)) }
                val (text, error) = f.send()
                assertNull(error); assertFalse(text.contains("operit_state_report")); assertTrue(f.warnings.isEmpty())
                assertNotNull("Successful parsing must actually reach normal report adoption", f.savedReport(f.frames.last()))
            }
            assertEquals(2, f.calls); assertEquals(0, f.executions); assertTrue(f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun malformedFirstAndToolContinuationKeepFactsAndNextMessageStillRuns(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            f.repairOutput = { _, attempt ->
                when (attempt) {
                    1 -> ""
                    2 -> "  <think>没有可提交的回复</think>  "
                    else -> throw AssertionError("Repeated blank repair request")
                }
            }
            f.output = { _, _ -> emit("已经生成的正文。<operit_state_report broken><activity_note>坏报告里的内容不能变成随记</activity_note></operit_state_report>") }
            val first = f.send()
            assertNull(first.second)
            assertEquals(1, f.repairCalls)
            assertTrue(first.first.contains("已经生成的正文。")); assertEquals(1, f.calls)
            assertNull(f.savedReport(f.frames.last()))
            val failedActivity = ActivityNotes.page(f.app, f.role, "activity", null, 0).getJSONArray("items").getJSONObject(0)
            val failedParts = ActivityNotes.page(f.app, f.role, "activity_part", failedActivity.getString("id"), 0).toString()
            assertFalse(failedParts.contains("坏报告里的内容不能变成随记"))
            assertTrue(failedParts.contains("report_failure"))
            f.output = { n, _ -> if (n == 2) emit("<tool name=\"sleep\"><param name=\"duration_ms\">0</param></tool>")
                else emit("已拿到工具结果。<operit_state_report>{") }
            val second = f.send()
            assertNull(second.second)
            assertTrue(second.first.contains("已拿到工具结果。"))
            assertFalse(second.first.contains("operit_state_report"))
            assertTrue(f.warnings.any { it.contains("本轮未修复成功") })
            assertEquals(2, f.repairCalls)
            assertEquals(3, f.calls); assertEquals(1, f.executions)
            assertNull(f.savedReport(f.frames.last()))
            val partialActivity = ActivityNotes.page(f.app, f.role, "activity", null, 0).getJSONArray("items").getJSONObject(0)
            val partialParts = ActivityNotes.page(f.app, f.role, "activity_part", partialActivity.getString("id"), 0).toString()
            assertTrue(partialParts.contains("TRUNCATED_REPORT"))
            val actions = SubjectActions.read(f.app, f.role, f.chat, null, 0).getJSONArray("items")
            assertTrue((0 until actions.length()).any { actions.getJSONObject(it).optString("status") == "completed" })
            f.output = { _, frame -> emit("失败后的下一条仍可回复。" + Fixture.report(frame)) }
            assertNull(f.send().second); assertEquals(4, f.calls); assertEquals(1, f.executions)
            assertTrue(f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun rejectedEnvelopeCanReadItsSourceAndResubmitWithoutRepeatingPublicTextOrTools(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            f.output = { _, _ -> emit("保留这一句。<operit_state_report broken><activity_note>不能泄露的坏报告</activity_note></operit_state_report>") }
            f.repairOutput = { history, attempt ->
                if (attempt == 1) {
                    "<operit_state_lookup>" + JSONObject().put("section", "source")
                        .put("id", f.frames.last().eventIds.first()) + "</operit_state_lookup>"
                } else {
                    assertEquals(2, attempt)
                    assertTrue(history.last().content.contains("宿主只读结果"))
                    Fixture.report(f.frames.last())
                }
            }
            val first = f.send()
            assertNull(first.second); assertEquals("保留这一句。", first.first.trim())
            assertNotNull(f.savedReport(f.frames.single()))
            assertEquals(1, f.calls); assertEquals(2, f.repairCalls); assertEquals(0, f.executions)
            assertTrue(f.warnings.isEmpty())
            val activity = ActivityNotes.page(f.app, f.role, "activity", null, 0).getJSONArray("items").getJSONObject(0)
            val parts = ActivityNotes.page(f.app, f.role, "activity_part", activity.getString("id"), 0).toString()
            assertFalse(parts.contains("不能泄露的坏报告"))

            f.output = { n, _ -> if (n == 2) emit("<tool name=\"sleep\"><param name=\"duration_ms\">0</param></tool>")
                else emit("工具完成后的正文。<operit_state_report>{") }
            // The previous three-write limit must not stop real, nonempty corrections.
            f.repairOutput = { _, attempt ->
                when (attempt) {
                    // Distinct malformed drafts make progress. An exact repeat must stop.
                    in 3..6 -> "<operit_state_report>{\"attempt\":$attempt"
                    7 -> Fixture.report(f.frames.last())
                    else -> throw AssertionError("Request after successful repair")
                }
            }
            val second = f.send()
            assertNull(second.second); assertTrue(second.first.contains("工具完成后的正文。"))
            assertFalse(second.first.contains("operit_state_report"))
            assertNotNull(f.savedReport(f.frames.last()))
            assertEquals(3, f.calls); assertEquals(7, f.repairCalls); assertEquals(1, f.executions)
            assertTrue(f.warnings.isEmpty()); assertTrue(f.uncaught.isEmpty())

            f.output = { _, _ -> emit("保留正文。<operit_state_report>{") }
            f.repairOutput = { _, attempt ->
                check(attempt <= 9)
                "<operit_state_report>{"
            }
            val repeated = f.send()
            assertNull(repeated.second)
            assertEquals("保留正文。", repeated.first.trim())
            assertNull(f.savedReport(f.frames.last()))
            assertEquals(9, f.repairCalls); assertEquals(1, f.executions)
        } finally { f.close() }
    }

    @Test fun alternatingPrivateRejectionsDoNotReplayACompletedToolOrBlockANewTurn(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            f.output = { n, _ ->
                if (n == 1) emit("<tool name=\"sleep\"><param name=\"duration_ms\">0</param></tool>")
                else emit("工具完成后的正文。<operit_state_report>{")
            }
            f.repairOutput = { _, attempt ->
                assertTrue(attempt <= 4)
                "<operit_state_report>{\"draft\":${attempt % 2}"
            }
            val first = f.send()
            assertNull(first.second)
            assertTrue(first.first.contains("工具完成后的正文。"))
            assertFalse(first.first.contains("draft"))
            assertNull(f.savedReport(f.frames.last()))
            assertEquals(2, f.calls)
            assertEquals(4, f.repairCalls)
            assertEquals(1, f.executions)

            f.output = { _, _ -> emit("下一轮。<operit_state_report>{") }
            f.repairOutput = { _, attempt ->
                assertTrue(attempt <= 8)
                if (attempt == 8) Fixture.report(f.frames.last())
                else "<operit_state_report>{\"draft\":${attempt % 2}"
            }
            val next = f.send()
            assertNull(next.second)
            assertEquals("下一轮。", next.first.trim())
            assertNotNull(f.savedReport(f.frames.last()))
            assertEquals(3, f.calls)
            assertEquals(8, f.repairCalls)
            assertEquals(1, f.executions)
        } finally { f.close() }
    }

    @Test fun cancelledBackgroundKeepsCompletedNoteAndDoesNotAdoptPartialReport(): Unit = runBlocking {
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        try {
            f.wake = true
            f.output = { _, _ -> emit("<activity_note>中断前完整留下的随记。</activity_note><operit_state_report>{")
                throw CancellationException("模拟网络或用户中断") }
            try { f.send(); fail("cancellation") } catch (_: CancellationException) { }
            assertNull(f.savedReport(f.frames.last()))
            val activity = ActivityNotes.page(f.app, f.role, "activity", null, 0).getJSONArray("items").getJSONObject(0)
            assertTrue(ActivityNotes.page(f.app, f.role, "activity_part", activity.getString("id"), 0).toString().contains("中断前完整留下的随记"))
            f.output = { _, frame -> emit("中断后的下一次。" + Fixture.report(frame)) }
            assertNull(f.send().second); assertEquals(2, f.calls); assertTrue(f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun nativeHttp400And402InFirstOrToolResponseRemainFailedTurns(): Unit = runBlocking {
        for (status in listOf(400, 402)) {
            for (afterTool in listOf(false, true)) {
                val scenario = "HTTP $status, " + if (afterTool) "tool continuation" else "first response"
                val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
                val httpCalls = AtomicInteger()
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    httpCalls.incrementAndGet()
                    val body = if (status == 400) {
                        """{"error":{"code":400,"message":"Thinking level is unsupported: THINKING_LEVEL_MINIMAL","status":"INVALID_ARGUMENT"}}"""
                    } else {
                        """[{"error":{"code":402,"message":"Your prepayment credits are depleted.","status":"RESOURCE_EXHAUSTED"}}]"""
                    }
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(status).message("Request rejected").body(body.toResponseBody()).build()
                }.build()
                val provider = GeminiProvider("https://example.test", SingleApiKeyProvider("test"), "gemini-test", client)
                try {
                    f.output = { _, _ -> emit("<tool name=\"sleep\"><param name=\"duration_ms\">0</param></tool>") }
                    f.requestStream = { history, index ->
                        if (afterTool && index == 1) {
                            f.revisableOutput(index, f.frames.last())
                        } else {
                            // Fake only HTTP. The actual Gemini serializer, revision stream,
                            // EnhancedAIService first/continuation readers and owner all run.
                            runBlocking {
                                provider.sendMessage(f.app, history, emptyList(), false, true, null,
                                    false, { _, _, _ -> }, null, { f.warnings.add(it) }, true, false, null)
                            }
                        }
                    }
                    val (_, failure) = f.send()
                    assertTrue("$scenario: ${failure?.stackTraceToString()}", failure is GeminiProvider.HttpStatusException)
                    assertEquals(scenario, status, (failure as GeminiProvider.HttpStatusException).statusCode)
                    assertEquals(scenario, 1, httpCalls.get())
                    assertTrue("$scenario: must not be retried", f.warnings.isEmpty())
                    assertEquals(scenario, if (afterTool) 1 else 0, f.executions)
                    assertNull(scenario, f.savedReport(f.frames.last()))
                    assertTrue("$scenario: ${f.uncaught}", f.uncaught.isEmpty())
                    assertTrue(scenario, f.host.isActive)

                    // A later user turn succeeds, and a completed tool is not executed again.
                    f.requestStream = null
                    f.output = { _, frame -> emit("下一轮仍可回复。" + Fixture.report(frame)) }
                    assertNull("$scenario: next user turn", f.send().second)
                    assertEquals("$scenario: no tool replay", if (afterTool) 1 else 0, f.executions)
                    assertTrue("$scenario: ${f.uncaught}", f.uncaught.isEmpty())
                } finally { f.close() }
                assertTrue("$scenario after cleanup: ${f.uncaught.map { it.stackTraceToString() }}", f.uncaught.isEmpty())
            }
        }
    }

    @Test fun preparationFailureReleasesBusyStateAndReportsItsActualCause(): Unit = runBlocking {
        NativeMarkdownSplitter.createBlockSession().destroy()
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        val errors = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val completed = AtomicInteger()
        val companionSuccesses = AtomicInteger()
        val preparationFailure = IllegalStateException("simulated history lookup failure")
        var rejectPreparation = true
        try {
            val delegate = f.delegate(errors, completed, hasUserMessageOverride = {
                if (rejectPreparation) throw preparationFailure
                true
            })
            f.sendThroughDelegate(delegate, "preparation failure", turnOptions = ChatTurnOptions(
                notifyReply = false, disableWarning = true,
                onCompanionFailure = { failures.add(it) },
                onCompanionComplete = { companionSuccesses.incrementAndGet() },
            ))

            val evidence = "errors=$errors; failures=$failures\n${f.failureDiagnostics()}"
            assertEquals(evidence, 0, f.calls)
            assertEquals(evidence, listOf(preparationFailure), failures.toList())
            assertEquals(evidence, 0, companionSuccesses.get())
            assertEquals(evidence, 0, completed.get())
            assertFalse(evidence, delegate.isChatLoading(f.chat))
            assertFalse(evidence, delegate.isLoading.value)
            assertFalse(evidence, f.chat in delegate.activeStreamingChatIds.value)
            assertTrue(evidence, delegate.inputProcessingStateByChatId.value[f.chat] is InputProcessingState.Error)
            assertTrue(evidence, f.uncaught.isEmpty())

            rejectPreparation = false
            errors.clear()
            f.sendThroughDelegate(delegate, "normal send after preparation failure")
            assertEquals(f.failureDiagnostics(), 1, f.calls)
            assertEquals(f.failureDiagnostics(), 1, completed.get())
            assertEquals(InputProcessingState.Completed, delegate.inputProcessingStateByChatId.value[f.chat])
            assertFalse(delegate.isChatLoading(f.chat))
            assertTrue("Next turn must not inherit the failure: $errors", errors.isEmpty())
        } finally { f.close() }
    }

    @Test fun cancelledWakeSignalsFailureAndTheNextUserTurnCanRun(): Unit = runBlocking {
        NativeMarkdownSplitter.createBlockSession().destroy()
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        val errors = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val completed = AtomicInteger()
        val companionSuccesses = AtomicInteger()
        try {
            val delegate = f.delegate(errors, completed)
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            f.wake = true
            f.onProviderCancellation = { cancelled.complete(Unit) }
            f.output = { _, _ ->
                started.complete(Unit)
                cancelled.await()
                throw CancellationException("simulated waiting provider cancelled")
            }
            val options = ChatTurnOptions(
                proactiveWake = true, hideUserMessage = true, notifyReply = false, disableWarning = true,
                onCompanionFailure = { failures.add(it) },
                onCompanionComplete = { companionSuccesses.incrementAndGet() },
            )
            val wake = launch {
                f.sendThroughDelegate(delegate, "cancelled wake", turnOptions = options)
            }
            try {
                withTimeout(30_000) { started.await() }
                // A different wake with identical settings never acquired this send.
                assertNull(delegate.cancelWakeAndWait(f.chat, options.copy()))
                assertFalse(cancelled.isCompleted)
                withTimeout(30_000) { requireNotNull(delegate.cancelWakeAndWait(f.chat, options)).join() }
                withTimeout(30_000) { wake.join() }
            } finally { wake.cancelAndJoin() }

            val evidence = "errors=$errors; failures=$failures\n${f.failureDiagnostics()}"
            assertEquals(evidence, 1, failures.size)
            assertTrue(evidence, failures.single() is CancellationException)
            assertEquals(evidence, 0, companionSuccesses.get())
            assertEquals(evidence, 0, completed.get())
            assertEquals(evidence, 0L, delegate.getTurnCompleteCounter(f.chat))
            assertFalse(evidence, delegate.isChatLoading(f.chat))
            assertFalse(evidence, delegate.isLoading.value)
            assertNull(evidence, delegate.getResponseStream(f.chat))
            assertEquals(evidence, InputProcessingState.Idle, delegate.inputProcessingStateByChatId.value[f.chat])
            assertTrue(evidence, ChatHistoryManager.getInstance(f.app).loadChatMessages(f.chat)
                .none { it.sender == "ai" && it.completedAt > 0L })

            f.wake = false
            f.onProviderCancellation = {}
            f.output = { _, frame -> emit("取消后台等待后，正常回复。" + Fixture.report(frame)) }
            errors.clear()
            f.sendThroughDelegate(delegate, "normal send immediately after cancelled wake")
            assertEquals(f.failureDiagnostics(), 2, f.calls)
            assertEquals(f.failureDiagnostics(), 1, completed.get())
            assertEquals(InputProcessingState.Completed, delegate.inputProcessingStateByChatId.value[f.chat])
            assertTrue("Next turn must not inherit cancellation: $errors", errors.isEmpty())
            assertTrue(f.failureDiagnostics(), f.uncaught.isEmpty())
        } finally { f.close() }
    }

    @Test fun turnCompleteCounterPublishesAfterBusyIsReleasedAndNextTurnIsAccepted(): Unit = runBlocking {
        NativeMarkdownSplitter.createBlockSession().destroy()
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        val errors = CopyOnWriteArrayList<String>()
        val completed = AtomicInteger()
        try {
            val delegate = f.delegate(errors, completed)
            repeat(2) { turn ->
                val busyAtCompletion = CompletableDeferred<Boolean>()
                // Group orchestration resumes directly from this counter. Observe inline
                // when it is published, before joining the send could hide an early signal.
                val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    delegate.turnCompleteCounterByChatId.first { (it[f.chat] ?: 0L) > turn.toLong() }
                    busyAtCompletion.complete(delegate.isChatLoading(f.chat))
                }
                try {
                    f.sendThroughDelegate(delegate, "completion publication turn ${turn + 1}")
                    val busy = withTimeout(30_000) { busyAtCompletion.await() }
                    val evidence = "turn=${turn + 1}; errors=$errors\n${f.failureDiagnostics()}"
                    assertFalse("A completion waiter must be allowed to claim the next turn: $evidence", busy)
                    assertEquals("The next send must reach the provider: $evidence", turn + 1, f.calls)
                    assertEquals(evidence, turn + 1, completed.get())
                    assertEquals(evidence, (turn + 1).toLong(), delegate.getTurnCompleteCounter(f.chat))
                    assertTrue(evidence, errors.isEmpty())
                    assertTrue(evidence, f.uncaught.isEmpty())
                } finally { observer.cancelAndJoin() }
            }
        } finally { f.close() }
    }

    @Test fun delegateHttp400ClearsFailedTurnAndAllowsNextSend(): Unit = runBlocking {
        assertDelegateHttpFailure(400)
    }

    @Test fun delegateHttp402ClearsFailedTurnAndAllowsNextSend(): Unit = runBlocking {
        assertDelegateHttpFailure(402)
    }

    @Test fun delegateAboveConfiguredWindowStillSendsAndPersistsReply(): Unit = runBlocking {
        assertDelegateWindowAdvisory(afterTool = false)
    }

    @Test fun delegateToolContinuationAboveConfiguredWindowRunsToolOnce(): Unit = runBlocking {
        assertDelegateWindowAdvisory(afterTool = true)
    }

    private suspend fun assertDelegateWindowAdvisory(afterTool: Boolean) {
        NativeMarkdownSplitter.createBlockSession().destroy()
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        val errors = CopyOnWriteArrayList<String>()
        val completed = AtomicInteger()
        val scenario = if (afterTool) "Delegate over-window tool continuation" else "Delegate over-window first request"
        val replyText = "超过提醒预算后仍正常回复。"
        try {
            val delegate = f.delegate(errors, completed)
            f.inputEstimate = if (afterTool) 100L else 70_361L
            if (afterTool) {
                // The first request fits. Only the completed tool receipt pushes the next
                // request over the configured advisory window, matching a growing turn.
                f.handler.registerTool("sleep", executor = { _: AITool ->
                    f.executions++
                    f.inputEstimate = 70_361L
                    ToolResult("sleep", true, StringResultData("本地实际回执"))
                })
            }
            f.output = { index, frame ->
                if (afterTool && index == 1) {
                    emit("<tool name=\"sleep\"><param name=\"duration_ms\">0</param></tool>")
                } else {
                    emit(replyText + Fixture.report(frame))
                }
            }
            f.sendThroughDelegate(delegate, scenario, maxTokens = 65_536)

            val evidence = "$scenario; errors=$errors; estimates=${f.requestInputEstimates}\n${f.failureDiagnostics()}"
            assertEquals(evidence, if (afterTool) listOf(100L, 70_361L) else listOf(70_361L), f.requestInputEstimates.toList())
            assertEquals(evidence, if (afterTool) 2 else 1, f.calls)
            assertEquals("$scenario: completed tools must not run again", if (afterTool) 1 else 0, f.executions)
            assertEquals(evidence, InputProcessingState.Completed, delegate.inputProcessingStateByChatId.value[f.chat])
            assertEquals("$scenario: one successful callback", 1, completed.get())
            assertEquals("$scenario: one successful turn", 1L, delegate.getTurnCompleteCounter(f.chat))
            assertFalse("$scenario: chat loading", delegate.isChatLoading(f.chat))
            assertFalse("$scenario: global loading", delegate.isLoading.value)
            assertFalse("$scenario: active stream", f.chat in delegate.activeStreamingChatIds.value)
            assertNull("$scenario: detached response", delegate.getResponseStream(f.chat))
            val reply = ChatHistoryManager.getInstance(f.app).loadChatMessages(f.chat).single { it.sender == "ai" }
            assertTrue("$scenario: saved reply", reply.content.contains(replyText))
            assertFalse("$scenario: report is not public reply text", reply.content.contains("operit_state_report"))
            assertTrue("$scenario: saved completion", reply.completedAt > 0L)
            assertNull("$scenario: saved stream detached", reply.contentStream)
            assertNotNull("$scenario: state report adopted", f.savedReport(f.frames.last()))
            if (afterTool) {
                val actions = SubjectActions.read(f.app, f.role, f.chat, null, 0).getJSONArray("items")
                assertTrue("$scenario: completed receipt remains available",
                    (0 until actions.length()).any { actions.getJSONObject(it).optString("status") == "completed" })
            }
            assertTrue(evidence, errors.isEmpty())
            assertTrue("$scenario: no retries", f.warnings.isEmpty())
            assertTrue(evidence, f.uncaught.isEmpty())
            assertTrue("$scenario: host remains active", f.host.isActive)
        } finally { f.close() }
        assertTrue("$scenario after cleanup: ${f.uncaught.map { it.stackTraceToString() }}", f.uncaught.isEmpty())
    }

    private suspend fun assertDelegateHttpFailure(status: Int) {
        // Do not skip the actual autoRead/Waifu parser when JNI is unavailable. CI builds
        // the production streamnative sources for the host JVM before running this test.
        NativeMarkdownSplitter.createBlockSession().destroy()
        val f = Fixture(RuntimeEnvironment.getApplication()); f.init()
        val errors = CopyOnWriteArrayList<String>()
        val completed = AtomicInteger()
        val httpCalls = AtomicInteger()
        val scenario = "Delegate HTTP $status"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            httpCalls.incrementAndGet()
            val body = if (status == 400) {
                """{"error":{"code":400,"message":"Thinking level is unsupported: THINKING_LEVEL_MINIMAL","status":"INVALID_ARGUMENT"}}"""
            } else {
                """[{"error":{"code":402,"message":"Your prepayment credits are depleted.","status":"RESOURCE_EXHAUSTED"}}]"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(status).message("Request rejected").body(body.toResponseBody()).build()
        }.build()
        val provider = GeminiProvider("https://example.test", SingleApiKeyProvider("test"), "gemini-test", client)
        try {
            val delegate = f.delegate(errors, completed)
            // Exceeding the client budget must reach the provider; a genuine HTTP error
            // still belongs to this failed turn and must not reach the global handler.
            f.inputEstimate = 70_361L
            f.requestStream = { history, _ -> runBlocking {
                provider.sendMessage(f.app, history, emptyList(), false, true, null,
                    false, { _, _, _ -> }, null, { f.warnings.add(it) }, true, false, null)
            } }
            f.sendThroughDelegate(delegate, scenario, maxTokens = 65_536)

            val failedState = delegate.inputProcessingStateByChatId.value[f.chat]
            val failureEvidence = "$scenario: $failedState; errors=$errors; HTTP calls=${httpCalls.get()}\n${f.failureDiagnostics()}"
            assertTrue(failureEvidence, failedState is InputProcessingState.Error)
            assertTrue(failureEvidence, (failedState as InputProcessingState.Error).message.contains(status.toString()))
            assertTrue("Error must reach the UI: $failureEvidence", errors.any { it.contains(status.toString()) })
            assertEquals("One HTTP request: $failureEvidence", 1, httpCalls.get())
            assertEquals("$scenario: provider reached above the advisory window", listOf(70_361L), f.requestInputEstimates.toList())
            assertTrue("$scenario: must not be retried", f.warnings.isEmpty())
            assertEquals("$scenario: no successful callback", 0, completed.get())
            assertEquals("$scenario: no successful turn", 0L, delegate.getTurnCompleteCounter(f.chat))
            assertFalse("$scenario: chat loading", delegate.isChatLoading(f.chat))
            assertFalse("$scenario: global loading", delegate.isLoading.value)
            assertFalse("$scenario: active stream", f.chat in delegate.activeStreamingChatIds.value)
            assertNull("$scenario: detached response", delegate.getResponseStream(f.chat))
            assertTrue("$scenario: rejected request must not create an AI reply",
                ChatHistoryManager.getInstance(f.app).loadChatMessages(f.chat).none { it.sender == "ai" })
            assertTrue("$scenario: uncaught exceptions=${f.uncaught.map { it.stackTraceToString() }}", f.uncaught.isEmpty())
            assertTrue("$scenario: host remains active", f.host.isActive)

            errors.clear()
            f.requestStream = null
            f.output = { _, frame -> emit("后续消息正常回复。" + Fixture.report(frame)) }
            f.sendThroughDelegate(delegate, "$scenario next send", maxTokens = 65_536)
            assertEquals("$scenario: next turn completed", InputProcessingState.Completed,
                delegate.inputProcessingStateByChatId.value[f.chat])
            assertEquals("$scenario: successful callback", 1, completed.get())
            assertEquals("$scenario: successful counter", 1L, delegate.getTurnCompleteCounter(f.chat))
            assertEquals("$scenario: no automatic resends", 1, httpCalls.get())
            assertEquals("$scenario: exactly two provider calls", 2, f.calls)
            assertFalse("$scenario: next turn loading", delegate.isChatLoading(f.chat))
            assertFalse("$scenario: next global loading", delegate.isLoading.value)
            assertNull("$scenario: next response detached", delegate.getResponseStream(f.chat))
            val reply = ChatHistoryManager.getInstance(f.app).loadChatMessages(f.chat).single { it.sender == "ai" }
            assertEquals("后续消息正常回复。", reply.content)
            assertTrue("$scenario: saved completion", reply.completedAt > 0L)
            assertNull("$scenario: saved stream detached", reply.contentStream)
            assertTrue("$scenario: next UI errors=$errors", errors.isEmpty())
            assertTrue("$scenario: uncaught exceptions=${f.uncaught.map { it.stackTraceToString() }}", f.uncaught.isEmpty())
        } finally { f.close() }
        assertTrue("$scenario after cleanup: ${f.uncaught.map { it.stackTraceToString() }}", f.uncaught.isEmpty())
    }
}
