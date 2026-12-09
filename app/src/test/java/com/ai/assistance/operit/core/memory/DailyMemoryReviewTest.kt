package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.MessageEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.OffsetDateTime

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryReviewTest {
    private lateinit var database: AppDatabase
    private lateinit var store: DailyMemoryStore
    private lateinit var review: DailyMemoryReview
    private val db get() = database.openHelper.writableDatabase
    private fun time(value: String) = OffsetDateTime.parse(value).toInstant().toEpochMilli()
    private val at = time("2026-12-06T10:00:00+08:00")
    private val due = time("2026-12-07T01:00:00+08:00")
    @Before fun open() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        store = DailyMemoryStore(db); review = DailyMemoryReview(db)
        database.chatDao().insertChat(ChatEntity(id = "chat", title = "chat", characterCardId = "a"))
        store.activate("a", "Asia/Shanghai", at)
        Unit
    }
    @After fun close() = database.close()
    private fun payload(source: String = "one") = JSONObject().put("title", "牛奶与预算").put("text", "当时提到牛奶")
        .put("kind", "event").put("tags", JSONArray().put("牛奶"))
        .put("evidence", JSONArray().put(JSONObject().put("source", source).put("start", 0).put("quote", "牛奶")))
    private fun source(id: String) = store.putSource("a", JSONObject().put("id", id).put("chat", "chat").put("message", 1)
        .put("generation", 1).put("variant", 0).put("author", "user").put("at", at).put("start", 0).put("text", "牛奶很好喝"))
    private fun collected(): String {
        source("one")
        val batch = requireNotNull(store.nextBatch("a", at)).getString("id")
        store.collect("a", batch, JSONObject().put("events", JSONArray().put(payload())).put("empty_sources", JSONArray()))
        return store.pool("a", null, 0).getJSONArray("items").getJSONObject(0).getString("id")
    }
    private fun decision(id: String, choice: String) = JSONObject().put("draft_id", id).put("expected_version", 1)
        .put("decision", choice).put("reason", "核对后决定")
    @Test fun reviewUsesLocalConfiguredHourAndRecoveryDoesNotAcceptTheOldTicket() {
        collected()
        assertNull(review.next("a", "chat", due - 1))
        val first = requireNotNull(review.next("a", "chat", due))
        assertNull(review.next("a", "chat", due))
        review.recover("a")
        val second = requireNotNull(review.next("a", "chat", due + 1))
        assertNotEquals(first.id, second.id)
        review.finish("a", first.id, "completed", due + 2)
        assertEquals("running", review.status("a", 0).getJSONArray("items").getJSONObject(0).getString("state"))
    }
    @Test fun aMissingPublicationReceiptCannotAdvanceThePoolOrDay() {
        val id = collected(); review.next("a", "chat", due)
        assertThrows(IllegalArgumentException::class.java) {
            review.decide("a", decision(id, "publish").put("operations", JSONArray().put("not-saved")))
        }
        assertEquals("pending", store.draft("a", id).getString("state"))
        assertEquals(0L, DailyMemoryContext(db).boundary("chat", due))
    }
    @Test fun deferredJudgementKeepsItsLocatorAndWaitsForEffectiveInteractionsNotAbsence() {
        val id = collected(); review.next("a", "chat", due)
        review.decide("a", decision(id, "defer").put("after_days", 2))
        assertNotNull(DailyMemoryContext(db).boundary("chat", due))
        assertTrue(DailyMemoryContext(db).sections("a", "chat", due).state.contains(id))
        assertNull(review.next("a", "chat", due + 30 * 86_400_000L))
        store.interaction("a", due); store.interaction("a", due + 1)
        assertNull(review.next("a", "chat", due + 30 * 86_400_000L))
        store.interaction("a", due + 86_400_000L)
        assertNotNull(review.next("a", "chat", due + 30 * 86_400_000L))
    }
    @Test fun collectionBacklogPreventsSealingEvenWhenTheReviewedDraftWasDiscarded() {
        val id = collected(); source("two"); review.next("a", "chat", due)
        review.decide("a", decision(id, "discard"))
        assertFalse(review.seal("a", "2026-12-06"))
        assertEquals(0L, DailyMemoryContext(db).boundary("chat", due))
    }
    @Test fun draftCorrectionsPreserveTheEarlierInterpretationAndRejectStaleVersions() {
        val id = collected()
        val next = store.amendDraft("a", id, 1, payload().put("kind", "interpretation"), "不能把口味推断成身体耐受")
        assertEquals(2, next.getInt("version"))
        assertThrows(IllegalArgumentException::class.java) { review.decide("a", decision(id, "discard")) }
        db.query("SELECT payload FROM dm_draft_history WHERE actor='a' AND id=? AND version=1", arrayOf(id)).use {
            assertTrue(it.moveToFirst()); assertEquals("event", JSONObject(it.getString(0)).getString("kind"))
        }
    }
    @Test fun unregisteredSummaryIsExcludedAndEditedTrustedSummaryLosesItsCoverage() = runBlocking {
        val id = collected(); review.next("a", "chat", due); review.decide("a", decision(id, "discard"))
        val day = time("2026-12-07T00:00:00+08:00")
        val projection = DailyMemoryContext(db)
        val old = ChatMessage(sender = "summary", content = "还包含昨天的旧摘要", timestamp = day + 1)
        val today = ChatMessage(sender = "user", content = "今天说的话", timestamp = day + 2)
        val trusted = ChatMessage(sender = "summary", content = "只总结今天", timestamp = day + 3)
        val messageId = database.messageDao().insertMessage(MessageEntity(chatId = "chat", sender = "summary", content = trusted.content, timestamp = trusted.timestamp, orderIndex = 2))
        projection.summary("chat", trusted, listOf(today))
        assertEquals(listOf(today, trusted), projection.filter("chat", listOf(old, today, trusted), day))
        assertEquals(trusted.timestamp, projection.latestSummary("chat", day))
        database.messageDao().updateMessageContent(messageId, "摘要被改过")
        assertNull(projection.latestSummary("chat", day))
    }
    @Test fun lateHistoryReturnsToReviewWithoutRollingTheWholeWindowBack() = runBlocking {
        val id = collected(); review.next("a", "chat", due); review.decide("a", decision(id, "discard"))
        assertNotNull(DailyMemoryContext(db).boundary("chat", due))
        database.messageDao().insertMessage(MessageEntity(chatId = "chat", sender = "user", content = "昨天漏同步的原话", timestamp = at + 1, orderIndex = 1))
        assertEquals("pending", review.status("a", 0).getJSONArray("items").getJSONObject(0).getString("state"))
        assertNotNull(DailyMemoryContext(db).boundary("chat", due))
        assertTrue(DailyMemoryContext(db).sections("a", "chat", due).state.contains("older_raw_pending"))
    }
    @Test fun aReplyCrossingMidnightKeepsItsRequestAndToolChain() = runBlocking {
        val id = collected(); review.next("a", "chat", due); review.decide("a", decision(id, "discard"))
        val day = time("2026-12-07T00:00:00+08:00")
        database.messageDao().insertMessage(MessageEntity(chatId = "chat", sender = "user", content = "跨午夜的请求", timestamp = day - 1000, orderIndex = 0))
        database.messageDao().insertMessage(MessageEntity(chatId = "chat", sender = "ai", content = "正在回复", timestamp = day + 1000, sentAt = day - 500, orderIndex = 1))
        assertTrue(requireNotNull(DailyMemoryContext(db).boundary("chat", due)) <= day-1000)
    }
    @Test fun finished2358TurnIsStillPresentForNew0001TurnAfterHandoff() = runBlocking {
        val id = collected(); review.next("a", "chat", due); review.decide("a", decision(id, "discard"))
        val day = time("2026-12-07T00:00:00+08:00")
        val messages = listOf(
            MessageEntity(chatId="chat", sender="user", content="更早的题外话", timestamp=day-35*60_000, orderIndex=0),
            MessageEntity(chatId="chat", sender="user", content="我们刚才说的预算", timestamp=day-8*60_000, orderIndex=1),
            MessageEntity(chatId="chat", sender="user", content="那这七天怎么安排", timestamp=day-2*60_000, orderIndex=2),
            MessageEntity(chatId="chat", sender="ai", content="已经答完这一轮", timestamp=day-60_000, sentAt=day-2*60_000, orderIndex=3),
            MessageEntity(chatId="chat", sender="user", content="那刚才说的第二个呢", timestamp=day+60_000, sentAt=day+60_000, orderIndex=4))
        messages.forEach { database.messageDao().insertMessage(it) }
        assertTrue(requireNotNull(DailyMemoryContext(db).boundary("chat", day+60_000)) <= day-8*60_000)
        assertTrue(requireNotNull(DailyMemoryContext(db).boundary("chat", due)) <= day-8*60_000)
    }
    @Test fun nextMorningDoesNotDiscardUncompressedPreviousNight() = runBlocking {
        val id = collected(); review.next("a", "chat", due); review.decide("a", decision(id, "discard"))
        val day = time("2026-12-07T00:00:00+08:00")
        database.messageDao().insertMessage(MessageEntity(chatId="chat", sender="user", content="晚安", timestamp=day-2*60_000, orderIndex=0))
        database.messageDao().insertMessage(MessageEntity(chatId="chat", sender="user", content="早上好", timestamp=day+9*60*60_000, orderIndex=1))
        assertEquals(0L, DailyMemoryContext(db).boundary("chat", day+9*60*60_000))
    }
    @Test fun committedSummarySurvivesMovingDayBoundaryAndLongAbsence() = runBlocking {
        val projection = DailyMemoryContext(db)
        val source = ChatMessage("user", "此前已经决定的事情", timestamp = at)
        val saved = ChatMessage("summary", "核对过的衔接摘要", timestamp = at + 1)
        database.messageDao().insertMessage(MessageEntity(chatId="chat", sender="summary",
            content=saved.content, timestamp=saved.timestamp, orderIndex=1))
        projection.summary("chat", saved, listOf(source))
        for (now in listOf(due, at + 86_400_001L, at + 30 * 86_400_000L)) {
            val cut = requireNotNull(projection.boundary("chat", now))
            assertEquals(saved.timestamp, cut)
            assertEquals(saved.timestamp, projection.latestSummary("chat", cut, now))
            val next = ChatMessage("user", "接着聊", timestamp = now)
            assertEquals(listOf(saved, next), projection.filter("chat", listOf(source, saved, next), cut))
        }
        assertNull(projection.latestSummary("chat", 0L, at))
    }

}
