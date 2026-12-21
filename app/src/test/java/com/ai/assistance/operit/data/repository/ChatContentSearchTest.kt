package com.ai.assistance.operit.data.repository

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import com.ai.assistance.operit.util.VoiceCallMessageText
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ChatContentSearchTest {
    private lateinit var db: AppDatabase
    private lateinit var search: ChatContentSearch

    @Before fun open(): Unit = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        db.chatDao().insertChat(ChatEntity(id = "a", title = "同名窗口"))
        db.chatDao().insertChat(ChatEntity(id = "b", title = "同名窗口", parentChatId = "a"))
        search = ChatContentSearch(db.messageDao())
    }

    @After fun close() = db.close()

    private suspend fun add(
        body: String, at: Long = 10, sender: String = "ai", chat: String = "a",
        hidden: Boolean = false, variant: Int = 0,
    ) {
        db.messageDao().insertMessage(MessageEntity(
            chatId = chat, sender = sender, content = body, timestamp = at, orderIndex = 0,
            displayMode = if (hidden) "HIDDEN_PLACEHOLDER" else "NORMAL",
            selectedVariantIndex = variant,
        ))
    }

    @Test fun locatorAndSearchUseTheSameSlotsWithoutShowingSummariesOrHiddenRowsAsHits(): Unit = runBlocking {
        add("日出", at = 8, sender = "system")
        add("日出", sender = "summary")
        add("日出", sender = "user", hidden = true)
        add("日出", hidden = true)
        add("看日出，日出真好看", sender = "user")
        add("日出在海上")
        add("另一个窗口日出", chat = "b")
        val unfiltered = db.messageDao().getLocatorPreviewsForChat("a", 48)
        assertEquals(listOf(0, 0, 1, 2, 3, 4), unfiltered.map { it.timestampOccurrence })
        assertEquals("summary", unfiltered[1].sender)
        assertEquals(listOf(1, 5, 5, 5, 5, 5), unfiltered.map { it.timestampCount })
        val found = search.inChat("a", "日出")
        assertEquals(listOf(4, 5), found.map { it.messageIndex })
        assertEquals(listOf(3, 4), found.map { it.timestampOccurrence })
        val byChat = search.acrossChats("日出")
        assertEquals(2, byChat.getValue("a").count)
        assertEquals("日出在海上", byChat.getValue("a").preview.previewContent)
        assertEquals(4, byChat.getValue("a").preview.timestampOccurrence)
        assertEquals(5, byChat.getValue("a").preview.timestampCount)
        assertEquals(0, byChat.getValue("b").preview.timestampOccurrence)
        assertEquals("另一个窗口日出", byChat.getValue("b").preview.previewContent)
    }

    @Test fun onlySelectedVariantInEachWindowMatchesAndMissingVariantKeepsItsSlot(): Unit = runBlocking {
        add("旧稿", variant = 1)
        add("旧稿", variant = 1, chat = "b")
        add("缺失版本的原稿", at = 20, variant = 2)
        db.messageVariantDao().insertVariants(listOf(
            MessageVariantEntity(chatId = "a", messageTimestamp = 10, variantIndex = 1, content = "正文甲"),
            MessageVariantEntity(chatId = "b", messageTimestamp = 10, variantIndex = 1, content = "正文乙"),
            MessageVariantEntity(chatId = "a", messageTimestamp = 10, variantIndex = 2, content = "备选稿"),
        ))
        assertTrue(search.inChat("a", "稿").isEmpty())
        assertTrue(search.acrossChats("稿").isEmpty())
        assertTrue(search.inChat("a", "乙").isEmpty())
        assertEquals(setOf("a"), search.acrossChats("甲").keys)
        val slots = db.messageDao().getLocatorPreviewsForChat("a", 48)
        assertEquals(listOf("正文甲", ""), slots.map { it.previewContent })
        assertEquals(0, slots.last().contentLength)
    }

    @Test fun excerptsAreBuiltAfterRemovingProtocolAndVoiceMetadata(): Unit = runBlocking {
        add("<think>隐藏词</think><tool_ab name=\"x\">隐藏词</tool_ab>" +
            "<tool_result_ab>隐藏词</tool_result_ab><status type=\"x\"/>可见正文")
        add("<reply_to sender=\"user\" timestamp=\"1\">隐藏词</reply_to>看看<attachment>隐藏词</attachment>", sender = "user")
        add("<meta provider=\"openai:responses_output_item\">隐藏词</meta><operit_state_report>隐藏词</operit_state_report>")
        add("继续<tool_result>隐藏词")
        add(VoiceCallMessageText.ASSISTANT_NOTE + "[quietly]可见声音")
        add(VoiceCallMessageText.direct("可见转写", false) + "【环境】隐藏词", sender = "user")
        add("[语音通话转写]【原话】通话正文【语气】隐藏词", sender = "user")
        assertTrue(search.acrossChats("隐藏词").isEmpty())
        assertTrue(search.inChat("a", "quietly").isEmpty())
        assertEquals(listOf("可见正文", "可见声音", "可见转写"),
            search.inChat("a", "可见").map { it.previewContent })
    }

    @Test fun singleCharactersAndWildcardsAreLiteralAndPagingKeepsChronologicalOrder(): Unit = runBlocking {
        add("ABC \n  50%_OFF", at = 100)
        repeat(67) { add("第${it}次", at = it.toLong()) }
        assertEquals(1, search.inChat("a", "_").size)
        assertEquals(1, search.acrossChats("%").getValue("a").count)
        assertEquals("ABC 50%_OFF", search.inChat("a", "abc 50%_off").single().previewContent)
        assertEquals((0L..66L).toList(), search.inChat("a", "次").map { it.timestamp })
        val hit = search.acrossChats("次").getValue("a")
        assertEquals(67, hit.count)
        assertEquals(66L, hit.preview.timestamp)
        assertTrue(search.acrossChats("   ").isEmpty())
    }

    @Test fun selectedBodyLargerThanCursorWindowStillFindsRealTextAfterLongToolResult(): Unit = runBlocking {
        add("原稿", variant = 1)
        val body = "<tool_result>🌙" + "长".repeat(730_000) + "仅在结果</tool_result>🌙真正原文"
        db.messageVariantDao().insertVariant(MessageVariantEntity(
            chatId = "a", messageTimestamp = 10, variantIndex = 1, content = body,
        ))
        assertTrue(search.acrossChats("仅在结果").isEmpty())
        assertEquals("🌙真正原文", search.inChat("a", "真正原文").single().previewContent)
    }
}
