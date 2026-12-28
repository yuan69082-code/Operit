package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ContactPersistenceTest {
    @Test fun usageBelongsOnlyToTheSavedUserRowEvenAfterEditingOrRemoval(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "甲"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "统计", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        val user = history.addMessage(chat, ChatMessage("user", "hello", 3000L))
        val id = requireNotNull(user.persistedMessageId)
        val usage = user.copy(sentAt = 3100L, inputTokens = 23L, outputTokens = 13L, cachedInputTokens = 3L)
        val other = history.addMessage(chat, ChatMessage("user", "邻行", 3000L, sentAt = 3100L, inputTokens = 77L))
        history.editMessage(chat, user, user.copy(content = "已编辑"))
        suspend fun submit(message: ChatMessage) =
            history.updateMessage(chat, message, ChatHistoryManager.TurnWrite.METRICS) { fail("不能重发用户事件") }
        assertNull(submit(usage.copy(persistedMessageId = null)))
        assertNull(submit(usage.copy(timestamp = 3001L)))
        val saved = requireNotNull(submit(usage))
        assertEquals("已编辑", saved.content)
        assertEquals(listOf(23L, 13L, 3L), listOf(saved.inputTokens, saved.outputTokens, saved.cachedInputTokens))
        assertNull(submit(usage))
        assertNull(submit(usage.copy(sentAt = 3101L)))
        assertTrue(history.deleteMessage(chat, user.timestamp, id))
        assertNull(submit(usage))
        assertEquals(other, history.loadChatMessages(chat).single())
    }

    @Test fun interruptedStreamClosesItsOriginalRowWithoutReportingSuccess(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "甲"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "中断", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        history.addMessage(chat, ChatMessage("user", "hello", 3000L))
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO +
            com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            val first = requireNotNull(history.updateMessage(chat, ChatMessage("ai", "first", 3200L,
                sentAt = 3100L, contentStream = com.ai.assistance.operit.util.stream.emptyStream())))
            val id = requireNotNull(first.persistedMessageId)
            val tail = first.copy(content = "first and last", contentStream = null)
            history.updateMessage(chat, tail, ChatHistoryManager.TurnWrite.INTERRUPTED) { fail("中断不是回复成功") }
            val last = history.loadChatMessages(chat).single { it.sender == "ai" }
            assertEquals(id, requireNotNull(last.persistedMessageId))
            assertEquals(tail.content, last.content)
            assertEquals(0L, last.completedAt)
            assertEquals(role, ContactLedger.savedAuthor(context, role, chat, id, last.timestamp, last.sender))
            val db = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).openHelper.writableDatabase
            db.query("SELECT streaming FROM local_message_authors WHERE message=?", arrayOf<Any>(id)).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            assertTrue(SubjectInteractionClock(context).snapshot(role).isNull("last_exchange"))
        }
    }

    @Test fun editingAConfirmedStreamAfterTransferDoesNotStartAnExchange(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val a = cards.createCharacterCard(CharacterCard("", "甲"))
        val b = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "X", messages = emptyList(), characterCardId = a)
            .also { history.saveChatHistory(it) }.id
        val clock = SubjectInteractionClock(context)
        history.addMessage(chat, ChatMessage("user", "问", 1200L))
        val stream = ChatMessage("ai", "答", 3200L, contentStream = com.ai.assistance.operit.util.stream.emptyStream())
        val final = stream.copy(content = "回答", contentStream = null, completedAt = 4000L)
        kotlinx.coroutines.withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(a)) {
            history.updateMessage(chat, stream)
            assertTrue(clock.snapshot(a).isNull("last_exchange"))
            history.updateMessage(chat, final)
        }
        val reply = history.loadChatMessages(chat).single { it.sender == "ai" }
        val id = requireNotNull(reply.persistedMessageId)
        history.updateChatCharacterBinding(chat, "乙", null, b)
        suspend fun author() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ContactLedger.savedAuthor(context, b, chat, id, reply.timestamp, reply.sender)
        }
        assertEquals(a, author())
        assertEquals(3200L, clock.snapshot(a).getLong("last_exchange"))
        assertTrue(clock.snapshot(b).isNull("last_assistant"))
        val edited = history.editMessage(chat, reply, reply.copy(content = "手动编辑"))
        assertEquals("unknown", author())
        assertTrue(clock.snapshot(b).isNull("last_assistant"))
        assertTrue(clock.snapshot(b).isNull("last_exchange"))
        assertTrue(history.deleteMessage(chat, reply.timestamp, id))
        assertTrue(runCatching { history.editMessage(chat, edited, reply) }.isFailure)
        assertEquals("问", history.loadChatMessages(chat).single().content)
    }

    @Test fun importedTwinsRetainIndependentLocalTargets(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "同刻"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "同刻", messages = List(2) { ChatMessage("ai", "同文", 7000L) },
            characterCardId = role).also { history.saveChatHistory(it) }.id
        val (one, two) = history.loadChatMessages(chat)
        assertNotEquals(requireNotNull(one.persistedMessageId), requireNotNull(two.persistedMessageId))
        val json = kotlinx.serialization.json.Json
        val serialized = json.encodeToString(ChatMessage.serializer(), two)
        assertFalse(serialized.contains("persistedMessageId"))
        assertNull(json.decodeFromString(ChatMessage.serializer(), serialized).persistedMessageId)
        assertFalse(history.deleteMessage(chat, one.timestamp))
        history.editMessage(chat, two, two.copy(content = "第二条"))
        assertEquals(listOf("同文", "第二条"), history.loadChatMessages(chat).map { it.content })
        assertTrue(history.deleteMessage(chat, two.timestamp, two.persistedMessageId))
        assertFalse(history.deleteMessage(chat, two.timestamp, two.persistedMessageId))
        assertEquals(one, history.loadChatMessages(chat).single())
    }

    @Test fun changingAWindowDoesNotTransferThePersonalClock(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val a = cards.createCharacterCard(CharacterCard("", "甲"))
        val b = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        val x = ChatHistory(title = "X", messages = emptyList(), characterCardId = a)
            .also { history.saveChatHistory(it) }.id
        val y = ChatHistory(title = "Y", messages = emptyList(), characterCardId = b)
            .also { history.saveChatHistory(it) }.id
        val clock = SubjectInteractionClock(context)
        suspend fun last(role: String) = clock.snapshot(role, 200000L).getLong("last_user")
        history.addMessage(y, ChatMessage("user", "给乙", 10000L))
        val recipients = mutableListOf<String>()
        history.updateMessage(x, ChatMessage("user", "给甲", 90000L)) { recipients.add(it) }
        history.updateChatCharacterBinding(x, "乙", null, b)
        assertEquals(90000L, last(a))
        assertEquals(10000L, last(b))
        history.updateMessage(x, ChatMessage("user", "编辑旧话", 90000L)) { recipients.add(it) }
        history.addMessage(x, ChatMessage("user", "新话给乙", 150000L)) { recipients.add(it) }
        history.updateChatCharacterBinding(x, "甲", null, a)
        assertEquals(listOf(a, b), recipients)
        assertEquals(90000L, last(a))
        assertEquals(150000L, last(b))
    }

    @Test fun anEditOrPromotionDoesNotInheritAuthorshipFromTheOriginalId(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val a = cards.createCharacterCard(CharacterCard("", "甲"))
        val b = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        for (next in listOf("甲原文", "乙重生", "手动编辑")) {
            val x = ChatHistory(title = "版本", messages = emptyList(), characterCardId = a)
                .also { history.saveChatHistory(it) }.id
            val trigger = "wake:$x:public"
            val first = history.persistWakeMessage(x, a, trigger, ChatMessage("ai", "甲原文")).message
            val id = ContactLedger.wakeMessageId(a, trigger)
            history.updateChatCharacterBinding(x, "乙", null, b)
            suspend fun author(version: Int = 0) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                ContactLedger.savedAuthor(context, b, x, id, first.timestamp, "ai", version)
            }
            assertEquals(a, author())
            if (next == "手动编辑") {
                history.updateMessage(x, first.copy(content = next))
            } else {
                history.addMessageVariant(x, first.timestamp, first.copy(content = next))
                history.selectMessageVariant(x, first.timestamp, 0)
                assertEquals("unknown", author(1))
                assertEquals(a, author())
                history.deleteMessageVariant(x, first.timestamp, 0)
            }
            assertEquals(next, history.loadChatMessages(x).single().content)
            assertEquals("unknown", author())
        }
    }

    @Test fun reopenOnlyTouchesTheGreetingCreatedByTheHost(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val a = cards.createCharacterCard(CharacterCard("", "甲"))
        val b = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        suspend fun chat() = ChatHistory(title = "X", messages = emptyList(), characterCardId = a)
            .also { history.saveChatHistory(it) }.id
        for (mode in listOf(ChatMessageDisplayMode.NORMAL, ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)) {
            val x = chat()
            val first = history.persistWakeMessage(x, a, "wake:$mode", ChatMessage("ai", "甲原文", displayMode = mode))
            history.updateChatCharacterBinding(x, "乙", null, b)
            assertFalse(history.syncOpeningStatement(x, b, "乙", ""))
            assertFalse(history.syncOpeningStatement(x, b, "乙", "乙开场"))
            history.updateChatCharacterBinding(x, "甲", null, a)
            assertEquals(first.message.content, history.loadRuntimeChatMessages(x).single().content)
            assertFalse(history.persistWakeMessage(x, a, "wake:$mode", first.message).newlySaved)
        }
        val x = chat()
        assertTrue(history.syncOpeningStatement(x, a, "甲", "初次"))
        assertTrue(history.syncOpeningStatement(x, a, "甲", "改后"))
        assertTrue(history.syncOpeningStatement(x, a, "甲", ""))
        assertTrue(history.loadChatMessages(x).isEmpty())
        assertTrue(history.syncOpeningStatement(x, a, "甲", "开场"))
        history.updateMessage(x, history.loadChatMessages(x).single().copy(content = "手动编辑"))
        assertFalse(history.syncOpeningStatement(x, a, "甲", ""))
        assertEquals("手动编辑", history.loadChatMessages(x).single().content)
    }

    @Test fun legacyResumeNeedsBothTheOriginalActivityAndItsClaimedTicket(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val role = cards.createCharacterCard(CharacterCard("", "甲"))
        val other = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "X", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        val ref = ActivityNotes.begin(context, role, chat, "wake:origin", "first")
        ActivityNotes.release(ref)
        val ticket = "resume:${ref.id}:3"
        val continued = ActivityNotes.begin(context, role, chat, "wake:$ticket", "next", ref.id)
        ActivityNotes.release(continued)
        val note = ChatMessage("ai", "first", displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)
        history.persistWakeMessage(chat, role, "wake:origin:note", note)
        history.persistWakeMessage(chat, role, "wake:$ticket:note", note.copy(content = "continued"))
        // Simulate the pre-index database. Only the original activity can prove the first note.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).openHelper.writableDatabase
                .execSQL("DELETE FROM local_message_authors WHERE chat=?", arrayOf<Any>(chat))
        }
        suspend fun expect(vararg expected: String) {
            assertEquals(expected.toList(), history.loadRuntimeChatMessages(chat).map { it.content })
            assertEquals(expected.toList(), history.loadRuntimeChatMessagesUpTo(chat, Long.MAX_VALUE).map { it.content })
            assertEquals(expected.toList(), history.loadMessagesAfterLatestSummaryInRange(chat).map { it.content })
        }
        fun claim(window: String) {
            CompanionStore(context).activityWrite(role, "life_run", ticket, "technical") {
                org.json.JSONObject().put("id", ticket).put("parent", "technical").put("owner", role)
                    .put("source_chat", window).put("activity", ref.id).put("dream", false).put("status", "claimed")
            }
        }
        expect("first")
        claim("Y")
        expect("first")
        claim(chat)
        expect("first", "continued")
        history.updateChatCharacterBinding(chat, "乙", null, other)
        expect()
        history.updateChatCharacterBinding(chat, "甲", null, role)
        expect("first", "continued")
    }

    @Test fun hiddenNotesBelongToTheirAuthorAcrossReassignment(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val cards = CharacterCardManager.getInstance(context)
        val owner = cards.createCharacterCard(CharacterCard("", "甲"))
        val other = cards.createCharacterCard(CharacterCard("", "乙"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "窗口", messages = emptyList(), characterCardId = owner)
            .also { history.saveChatHistory(it) }.id
        history.persistWakeMessage(chat, owner, "wake:one:public", ChatMessage("ai", "公开"))
        val note = ChatMessage("ai", "甲随记", displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)
        history.persistWakeMessage(chat, owner, "wake:one:note", note)
        suspend fun assertHistory(vararg expected: String) {
            val complete = history.loadRuntimeChatMessages(chat)
            assertEquals(expected.toList(), complete.map { it.content })
            assertEquals(complete, history.loadRuntimeChatMessagesUpTo(chat, Long.MAX_VALUE))
            assertEquals(complete, history.loadMessagesAfterLatestSummaryInRange(chat))
        }
        assertHistory("公开", "甲随记")
        history.updateChatCharacterBinding(chat, "乙", null, other)
        assertHistory("公开")
        history.persistWakeMessage(chat, other, "wake:one:note", note.copy(content = "乙随记"))
        assertHistory("公开", "乙随记")
        history.updateChatCharacterBinding(chat, "甲", null, owner)
        assertHistory("公开", "甲随记")
        assertEquals(1, ContactLedger.read(context, owner, chat).optInt("unanswered"))
        assertEquals(0, ContactLedger.read(context, other, chat).optInt("unanswered"))
    }

    @Test fun upsertAfterWakeAndReplayDoNotReviveAnAnsweredContact(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(ChatHistoryManager::class.java, CharacterCardManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        val role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "联系回执"))
        val history = ChatHistoryManager.getInstance(context)
        val chat = ChatHistory(title = "计数", messages = emptyList(), characterCardId = role)
            .also { history.saveChatHistory(it) }.id
        fun count() = ContactLedger.read(context, role, chat).optInt("unanswered")
        val message = ChatMessage("ai", "hello")
        history.persistWakeMessage(chat, role, "first:note", message.copy(displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER))
        assertEquals(0, count())
        val wake = history.persistWakeMessage(chat, role, "first:public", message)
        assertTrue(wake.newlySaved)
        assertEquals(1, count())
        assertEquals(wake.message.timestamp, ContactLedger.read(context, role, chat).getLong("last_contact_at"))
        val user = ChatMessage("user", "收到")
        history.updateMessage(chat, user)
        assertEquals(0, count())
        assertFalse(history.persistWakeMessage(chat, role, "first:public", message).newlySaved)
        assertEquals(0, count())
        history.persistWakeMessage(chat, role, "second:public", message)
        history.updateMessage(chat, user.copy(content = "更正旧消息"))
        assertEquals(1, count())
        history.addMessage(chat, ChatMessage("user", "新消息"))
        assertEquals(0, count())
    }
}
