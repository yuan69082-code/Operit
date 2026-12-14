package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryCaptureTest {
    private lateinit var database: AppDatabase
    private lateinit var store: DailyMemoryStore
    private lateinit var capture: DailyMemoryCapture
    private val now = System.currentTimeMillis()
    private val later get() = now + 120_000L
    @Before fun open() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(database.openHelper.writableDatabase)
        store = DailyMemoryStore(database.openHelper.writableDatabase)
        capture = DailyMemoryCapture(database.openHelper.writableDatabase)
        for ((id, actor) in listOf("chat" to "a", "other" to "b"))
            database.chatDao().insertChat(ChatEntity(id = id, title = id, characterCardId = actor))
        database.chatDao().insertChat(ChatEntity(id = "group", title = "group", characterCardId = "a", characterGroupId = "group"))
        store.activate("a", "Asia/Shanghai", now)
        Unit
    }
    @After fun close() = database.close()
    private suspend fun message(text: String, sender: String = "user", chat: String = "chat", at: Long = now,
                                variant: Int = 0, display: String = "NORMAL") = database.messageDao().insertMessage(
        MessageEntity(chatId = chat, sender = sender, content = text, timestamp = at, orderIndex = 0,
            selectedVariantIndex = variant, displayMode = display))
    private fun all(): List<JSONObject> {
        val output = mutableListOf<JSONObject>()
        var offset = 0
        do {
            val page = store.sources("a", null, offset)
            val items = page.getJSONArray("items")
            for (i in 0 until items.length()) output.add(store.source("a", items.getJSONObject(i).getString("id")))
            if (page.isNull("next_offset")) break
            offset = page.getInt("next_offset")
        } while (true)
        return output
    }
    private fun drain(active: Set<String> = emptySet()) {
        for (i in 0 until 100) if (!capture.step("a", later, active)) return
        fail("capture did not finish within bounded fixture")
    }
    @Test fun disabledPoolKeepsDirectQuotesButSkipsChatEditsLateSyncAndReseeding(): Unit = runBlocking {
        store.setPool("a", false, now)
        val original = message("不要补进池", at = now + 1)
        message("这句要直接记住", at = now + 2)
        assertEquals(0, store.status("a").getInt("dirty_messages"))
        val point = capture.currentQuote("a", "chat", "这句要直接记住")
        assertEquals("outside_pool", store.source("a", point.getString("source")).getString("status"))
        assertNull(store.nextBatch("a", later))
        store.setPool("a", true, now + 10)
        store.activate("a", "Asia/Shanghai", now + 11)
        database.messageDao().updateMessageContent(original, "改过也不要补")
        message("另一台手机迟到的消息", at = now + 4)
        message("现在重新开始", at = now + 12)
        drain()
        val batch = requireNotNull(store.nextBatch("a", later))
        assertEquals("现在重新开始", store.batchSources("a", batch).values.single().getString("text"))
        assertEquals(2, all().size)
    }

    @Test fun initialPairingAppliesTheSwitchBeforeSeedingHistory(): Unit = runBlocking {
        message("另一台已经关闭新增", chat = "other")
        store.activate("b", "Asia/Shanghai", now, pool = JSONObject().put("enabled", false).put("changed_at", now))
        assertFalse(store.poolEnabled("b"))
        assertEquals(0, store.status("b").getInt("dirty_messages"))
        assertTrue(store.poolEnabled("a"))
    }

    @Test fun quickSaveUsesOnlyUniqueLiteralInCurrentUserTurn(): Unit = runBlocking {
        message("🥛这次牛奶很好喝，牛奶还剩半杯")
        val point = capture.currentQuote("a", "chat", "这次牛奶很好喝")
        assertEquals(2, point.getInt("start"))
        assertEquals("这次牛奶很好喝", point.getString("quote"))
        assertEquals("user", store.source("a", point.getString("source")).getString("author"))
        assertThrows(IllegalArgumentException::class.java) { capture.currentQuote("a", "chat", "牛奶") }
        assertThrows(IllegalArgumentException::class.java) { capture.currentQuote("a", "chat", "我已经耐受了") }
    }

    @Test fun unansweredUserSurvivesButOtherActorsGroupsAndHostWakePromptsDoNotBecomeQuotes() = runBlocking {
        message("只剩十块钱，得过七天")
        message("另一个助手的原话", chat = "other")
        message("群聊原话", chat = "group")
        message("系统唤醒指令", display = "HIDDEN_PLACEHOLDER", at = now + 1)
        message("还在输出的回答", sender = "ai", at = now + 2)
        drain(setOf("chat"))
        assertEquals(listOf("只剩十块钱，得过七天"), all().map { it.getString("text") })
        assertEquals(0, store.effectiveDays("a")) // capture/transport is not an interaction
        drain()
        assertEquals(2, all().size)
    }
    @Test fun killBetweenSourceAndCursorRollsBackTogetherThenReplaysOnce() = runBlocking {
        message("牛奶这次很好喝")
        assertThrows(IllegalStateException::class.java) { store.transaction {
            assertTrue(capture.step("a", later)); error("process died before commit")
        } }
        assertTrue(all().isEmpty())
        capture = DailyMemoryCapture(database.openHelper.writableDatabase)
        drain(); val first = all().single().getString("id")
        drain()
        assertEquals(first, all().single().getString("id"))
        assertEquals(0, store.status("a").getInt("dirty_messages"))
    }
    @Test fun explicitCurrentCaptureDoesNotWaitForTheHelperOrPublishAFormalMemory(): Unit = runBlocking {
        message("牛奶很好喝")
        assertFalse(capture.step("a", now))
        val result = capture.current("a", "chat", now, 0, now)
        assertEquals(1, all().size)
        assertFalse(result.getBoolean("capture_pending"))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        assertEquals(0, store.effectiveDays("a"))
        assertThrows(IllegalArgumentException::class.java) { capture.current("a", "other", now, 0, now) }
    }
    @Test fun hugeAttachmentsSplitAcrossReadsRemainExcludedAndUnicodeOffsetsStayLiteral() = runBlocking {
        val raw = "牛奶😀".repeat(1000) + "<attachment type=\"system\">" + "这不是用户的话".repeat(2000) +
            "</attachment>" + "今天的生活😀".repeat(1000) + "<tool_result_a>调用结果</tool_result_a>尾声"
        message(raw)
        drain()
        val spans = all().sortedBy { it.getInt("start") }
        assertTrue(spans.size > 2)
        assertEquals("牛奶😀".repeat(1000) + "今天的生活😀".repeat(1000) + "尾声", spans.joinToString("") { it.getString("text") })
        for (s in spans) {
            val text = s.getString("text")
            assertTrue(text.length <= DailyMemoryContract.SOURCE_CHARS)
            val start = raw.offsetByCodePoints(0, s.getInt("start"))
            assertEquals(text, raw.substring(start, start + text.length))
        }
    }
    @Test fun missingSelectedVariantWaitsAndNeverReadsTheUnselectedAnswer() = runBlocking {
        message("不应收集的旧回答", sender = "ai", variant = 1)
        assertFalse(capture.step("a", later))
        database.messageVariantDao().insertVariant(MessageVariantEntity(chatId = "chat", messageTimestamp = now, variantIndex = 1, content = "选择的回答"))
        drain()
        assertEquals("选择的回答", all().single().getString("text"))
        assertEquals(1, all().single().getInt("variant"))
    }
    @Test fun editsInvalidateTheCursorWithoutAcknowledgingNewContentOrDuplicatingStablePrefixes() = runBlocking {
        val prefix = "a".repeat(2960)
        val id = message(prefix + "旧结尾")
        assertTrue(capture.step("a", later))
        database.messageDao().updateMessageContent(id, prefix + "新结尾")
        capture = DailyMemoryCapture(database.openHelper.writableDatabase)
        drain()
        assertEquals(listOf(prefix, "新结尾"), all().sortedBy { it.getInt("start") }.map { it.getString("text") })
        assertEquals(0, store.status("a").getInt("dirty_messages"))
    }
    @Test fun activationSeedsTodayButDoesNotRelearnTheWholeOldHistory() = runBlocking {
        val floor = store.config("a")!!.getLong("source_floor")
        message("昨天旧聊天", chat = "other", at = floor - 1)
        message("今天已经聊过的", chat = "other", at = floor + 1)
        store.activate("b", "Asia/Shanghai", now)
        while (capture.step("b", later)) { }
        val rows = store.sources("b", null, 0).getJSONArray("items")
        assertEquals(1, rows.length())
        assertEquals("今天已经聊过的", store.source("b", rows.getJSONObject(0).getString("id")).getString("text"))
    }
    @Test fun streamingFilterHandlesEveryBoundaryAndBoundsItsState() {
        val raw = "a😀<attachment x='>'><think>秘密</think>" + "隐私".repeat(500) +
            "</attachment>b<meta x='abc'/><thinking>分析</thinking>c < 3<x<attachment>系统附加</attachment>末尾"
        val expected = "a😀bc < 3<x末尾"
        for (size in listOf(1, 2, 3, 7, 41)) {
            var offset = 0; var state = ""; val output = StringBuilder()
            val total = raw.codePointCount(0, raw.length)
            while (offset < total) {
                val end = minOf(total, offset + size)
                val part = raw.substring(raw.offsetByCodePoints(0, offset), raw.offsetByCodePoints(0, end))
                val result = DailyMemorySourceFilter.read(part, offset, state, end == total)
                result.spans.forEach { output.append(it.text) }
                assertTrue(result.consumed > 0); assertTrue(result.state.length < 500)
                offset += result.consumed; state = result.state
            }
            assertEquals("chunk size $size", expected, output.toString())
        }
    }
}
