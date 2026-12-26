package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.sync.SyncHttpError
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

    private fun several(count: Int): List<String> {
        source("one")
        val batch = requireNotNull(store.nextBatch("a", at)).getString("id")
        val events = JSONArray(List(count) { payload().put("title", "片段$it") })
        store.collect("a", batch, JSONObject().put("events", events).put("empty_sources", JSONArray()))
        return List(count) { "$batch:$it" }
    }
    private fun discard(ids: List<String>) = JSONObject().put("draft_ids", JSONArray(ids))
        .put("decision", "discard").put("reason", "重试时改了说法")
    private fun packet(id: String, details: JSONObject) = JSONObject()
        .put("action", "review").put("id", id).put("details", details)

    @Test fun duplicateDraftIsCorrectableBeforeAnyDraftIsDiscarded() {
        val ids = several(2)
        val issue = assertThrows(DailyMemoryContract.Issue::class.java) {
            runBlocking {
                review.submit("a", discard(ids + ids.first()), { null }) { fail("invalid batch sent") }
            }
        }
        assertEquals("draft_ids[2]", issue.field)
        for (id in ids) assertEquals("pending", store.draft("a", id).getString("state"))
        val sent = mutableListOf<String>()
        runBlocking { review.submit("a", discard(ids), { null }) { sent.add(it.getString("draft_id")) } }
        assertEquals(ids, sent)
        for (id in ids) assertEquals("discarded", store.draft("a", id).getString("state"))
    }

    @Test fun sameDiscardResumesOriginalReasonAndSkipsTheFinishedFirstRow() = runBlocking {
        val ids = several(3)
        review.decide("a", decision(ids[0], "discard"))
        val frozen = packet(ids[1], decision(ids[1], "discard"))
        val sent = mutableListOf<JSONObject>()
        val receipt = review.submit("a", discard(ids), { if (it == ids[1] + ":1") frozen else null }) {
            sent.add(it)
        }
        assertTrue(receipt.getBoolean("saved"))
        assertEquals(3, receipt.getInt("count"))
        assertEquals(2, receipt.getInt("applied"))
        assertEquals(1, receipt.getInt("resumed"))
        assertEquals(1, receipt.getInt("skipped"))
        assertEquals(ids.drop(1), sent.map { it.getString("draft_id") })
        assertEquals("核对后决定", sent.first().getString("reason"))
        for ((index, id) in ids.withIndex()) {
            val row = store.draft("a", id)
            assertEquals(2, row.getInt("version"))
            assertEquals(if (index == 2) "重试时改了说法" else "核对后决定",
                JSONObject(row.getString("result")).getString("reason"))
        }
        val replay = review.submit("a", decision(ids[0], "discard").put("reason", "又一次"), { null }) {
            fail("sent a second discard")
        }
        assertTrue(replay.getBoolean("skipped"))
    }

    @Test fun editedDraftAnotherDecisionAndRemoteVersionConflictDoNotBlockLaterRows() = runBlocking {
        val ids = several(5)
        store.amendDraft("a", ids[0], 1, payload().put("title", "已修订"), "保留修订")
        val pending = packet(ids[1], decision(ids[1], "defer").put("after_days", 2))
        val sent = mutableListOf<String>()
        val result = review.submit("a", discard(ids), { if (it == ids[1] + ":1") pending else null }) {
            val id = it.getString("draft_id")
            sent.add(id)
            if (id == ids[2]) throw SyncHttpError("memory_draft_version_changed")
        }
        assertFalse(result.getBoolean("saved"))
        assertFalse(result.getBoolean("stop_repair"))
        assertEquals(3, result.getInt("remaining"))
        assertEquals(2, result.getInt("count"))
        assertEquals(ids.drop(2), sent)
        val conflicts = result.getJSONArray("conflicts")
        assertEquals(listOf(1, 2, 3), (0 until conflicts.length()).map { conflicts.getJSONObject(it).getInt("at") })
        for (id in ids.take(3)) assertEquals("pending", store.draft("a", id).getString("state"))
        for (id in ids.drop(3)) assertEquals("discarded", store.draft("a", id).getString("state"))
        assertFalse(review.seal("a", "2026-12-06"))
    }

    @Test fun lostAckStopsRemainingWritesAndDoesNotReportTheBatchSaved() = runBlocking {
        val ids = several(3)
        var calls = 0
        val result = review.submit("a", discard(ids), { null }) {
            if (++calls == 2) throw java.io.IOException("connection closed")
        }
        assertEquals(2, calls)
        assertFalse(result.getBoolean("saved"))
        assertTrue(result.getBoolean("stop_repair"))
        assertEquals(2, result.getInt("unconfirmed_from"))
        assertEquals(1, result.getInt("count"))
        assertEquals(2, result.getInt("remaining"))
        assertEquals("discarded", store.draft("a", ids[0]).getString("state"))
        for (id in ids.drop(1)) assertEquals("pending", store.draft("a", id).getString("state"))
    }

    @Test fun resumingAnOriginalPublicationStillRequiresProof() {
        val id = collected()
        val original = decision(id, "publish").put("operations", JSONArray().put("unknown"))
        val retry = JSONObject(original.toString()).put("reason", "重试")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { review.submit("a", retry, { packet(id, original) }) { fail("unverified publication sent") } }
        }
        assertEquals("pending", store.draft("a", id).getString("state"))
    }

    @Test fun closingIntakeLeavesOldDraftsReviewableAndAllowsTheDayToFinish() {
        val id = collected()
        source("waiting")
        store.setPool("a", false, at + 1000)
        assertEquals(1, store.status("a").getInt("pool_pending"))
        assertNotNull(review.next("a", "chat", due))
        val page = review.batch("a", "2026-12-06")
        assertFalse(page.getBoolean("source_collection_pending"))
        assertEquals(id, page.getJSONArray("items").getJSONObject(0).getString("id"))
        review.decide("a", decision(id, "discard"))
        assertEquals("published", review.status("a", 0).getJSONArray("items").getJSONObject(0).getString("state"))
        assertEquals(0, store.status("a").getInt("pool_pending"))
        assertEquals("牛奶很好喝", store.source("a", "one").getString("text"))
        assertFalse(store.poolEnabled("a"))
    }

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
    @Test fun comparisonRequiresAMatchingPublishedVersionAndAllItsPrivateSources() {
        val draft = collected()
        val day = "2026-12-06"
        fun suggestions(chat: String = "chat") = review.batch("a", day, chat = chat).getJSONArray("comparison")
        val record = JSONObject().put("kind", "event").put("title", "买牛奶")
            .put("layer", 1).put("importance", .3).put("protected", false).put("state", "active")
        DailyMemoryIndex(db).put("a", "old", 1, "买牛奶", "牛奶与一段具体往事", listOf("牛奶"), "event",
            at - 100, at, "local", null, JSONArray())
        store.registerRecord("a", "old", 1, record, at - 100, "saved", at)
        assertEquals(0, suggestions().length())
        store.putSource("a", JSONObject().put("id", "earlier").put("chat", "chat").put("message", 2)
            .put("generation", 1).put("variant", 0).put("author", "user").put("at", at - 100).put("start", 0).put("text", "买牛奶"))
        db.execSQL("INSERT INTO dm_point(actor,source,point,start,end,quote,uuid,version,receipt) VALUES('a','earlier','p',1,3,'牛奶','old',1,'saved')")
        val row = suggestions().getJSONObject(0)
        assertEquals(draft, row.getString("draft_id"))
        assertEquals("old", row.getJSONArray("candidates").getJSONObject(0).getString("uuid"))
        assertFalse(row.toString().contains("具体往事"))
        assertEquals(0, suggestions("other").length())
        store.registerRecord("a", "old", 2, record, at - 100, "updated", at)
        assertEquals(0, suggestions().length())
        assertEquals(1, store.draft("a", draft).getInt("version"))
    }

    @Test fun unchangedDraftCheckKeepsItsVersionAndDoesNotCloseTheDay() {
        val id = collected()
        val row = store.amendDraft("a", id, 1, payload(), "核对原文，没有新事实", validateOnly = true)
        assertTrue(row.getBoolean("unchanged"))
        assertEquals(1, store.draft("a", id).getInt("version"))
        db.query("SELECT count(*) FROM dm_draft_history WHERE actor=? AND id=?", arrayOf("a", id)).use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
        assertEquals("pending", store.draft("a", id).getString("state"))
        assertFalse(review.seal("a", "2026-12-06"))
        val changed = store.amendDraft("a", id, 1, payload().put("text", "牛奶很好喝"), "补充原话", validateOnly = true)
        assertFalse(changed.optBoolean("unchanged"))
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
