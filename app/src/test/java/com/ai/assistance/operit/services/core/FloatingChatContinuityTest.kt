package com.ai.assistance.operit.services.core

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.stream.emptyStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FloatingChatContinuityTest {
    private lateinit var context: Context
    private lateinit var host: CoroutineScope
    private lateinit var main: ChatHistoryDelegate
    private lateinit var floating: ChatHistoryDelegate
    private lateinit var chat: String
    private val live = ConcurrentHashMap<Pair<String, Long>, ChatMessage>()
    private val peerWrites = AtomicInteger()

    @Before fun setup() = runBlocking {
        // These integration tests use runBlocking and real database I/O. A test
        // dispatcher's virtual delay never advances here, leaving a peer's
        // display update asleep after selection finishes (CI timed out at line 85).
        Dispatchers.setMain(Dispatchers.Unconfined)
        context = RuntimeEnvironment.getApplication()
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        val history = ChatHistory(title = "小窗与主界面", messages = emptyList())
        ChatHistoryManager.getInstance(context).saveChatHistory(history)
        chat = history.id
        host = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        fun delegate() = ChatHistoryDelegate(context, host, ChatSelectionMode.LOCAL_ONLY,
            onTokenStatisticsLoaded = { _, _, _, _ -> }, getEnhancedAiService = { null })
        main = delegate(); floating = delegate()
        main.liveMessage = { id, timestamp -> live[id to timestamp] }
        main.onMessagePersisted = { _, _ -> peerWrites.incrementAndGet() }
        floating.onMessagePersisted = { id, message ->
            if (message.contentStream == null) live.remove(id to message.timestamp) else live[id to message.timestamp] = message
            host.launch { main.displayPersistedMessage(id, message) }
        }
        main.switchChat(chat, syncToGlobal = false)
        floating.switchChat(chat, syncToGlobal = false)
        withTimeout(5_000) { main.currentChatId.first { it == chat }; floating.currentChatId.first { it == chat } }
        Unit
    }

    @After fun cleanup() = runBlocking {
        if (::host.isInitialized) host.coroutineContext[Job]?.cancelAndJoin()
        Dispatchers.resetMain()
    }

    @Test fun detachedUiKeepsOneSavedInputAndTheOriginalStreamThenTheCompletedReply() = runBlocking {
        val view = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        view.launch { floating.chatHistory.collect { } }
        val finishReply = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val user = ChatMessage(sender = "user", content = "关小窗后也继续", timestamp = 100L)
        val response = ChatMessage(sender = "ai", content = "", timestamp = 101L, contentStream = emptyStream())
        // Controlled provider completion; real history persistence/display entry points below.
        val work = host.launch {
            calls.incrementAndGet()
            floating.addMessageToChat(user, chat)
            floating.addMessageToChat(response, chat)
            started.complete(Unit)
            finishReply.await()
            floating.addMessageToChat(response.copy(content = "同一次回复已完成", contentStream = null), chat)
        }
        withTimeout(5_000) { started.await(); main.chatHistory.first { it.any { m -> m.timestamp == 101L } } }
        view.cancel() // Closing the UI does not own the application's running turn.
        assertTrue(work.isActive)
        assertSame(response.contentStream, main.chatHistory.value.last().contentStream)
        main.reloadChatMessagesSmart(chat)
        assertSame(response.contentStream, main.chatHistory.value.last().contentStream)
        finishReply.complete(Unit)
        withTimeout(5_000) { work.join(); main.chatHistory.first { it.lastOrNull()?.content == "同一次回复已完成" } }
        assertEquals(1, calls.get())
        assertEquals(0, peerWrites.get()) // UI mirroring must never persist/re-trigger hooks itself.
        val saved = main.getChatHistory(chat)
        assertEquals(1, saved.count { it.timestamp == 100L })
        assertEquals(1, saved.count { it.timestamp == 101L })
        assertNull(main.chatHistory.value.last().contentStream)
    }

    @Test fun oldConversationUpdatesCannotReplaceTheSelectedConversation() = runBlocking {
        val other = ChatHistory(title = "另一条聊天", messages = listOf(ChatMessage(sender = "user", content = "另一位", timestamp = 200L)))
        ChatHistoryManager.getInstance(context).saveChatHistory(other)
        main.switchChat(other.id, syncToGlobal = false)
        withTimeout(5_000) { main.chatHistory.first { it.any { m -> m.timestamp == 200L } } }
        floating.addMessageToChat(ChatMessage(sender = "user", content = "仍属于原聊天", timestamp = 100L), chat)
        main.displayPersistedMessage(chat, ChatMessage(sender = "ai", content = "旧窗口回复", timestamp = 101L))
        main.reloadChatMessagesSmart(chat)
        assertEquals(other.id, main.currentChatId.value)
        assertEquals(listOf(200L), main.chatHistory.value.map { it.timestamp })
    }
}
