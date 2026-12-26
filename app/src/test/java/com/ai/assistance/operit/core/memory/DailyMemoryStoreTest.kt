package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryStoreTest {
    private lateinit var database: AppDatabase
    private lateinit var store: DailyMemoryStore
    private val now = 1_800_000_000_000L
    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(database.openHelper.writableDatabase)
        store = DailyMemoryStore(database.openHelper.writableDatabase)
        store.activate("a", "Asia/Shanghai", now)
        store.activate("b", "Asia/Shanghai", now)
    }
    @After fun close() = database.close()
    private fun source(id: String = "one", actor: String = "a", text: String = "牛奶很好喝，但预算只剩十块钱。") {
        store.putSource(actor, JSONObject().put("id", id).put("chat", "chat-$actor").put("message", 1)
            .put("generation", 1).put("variant", 0).put("author", "user").put("at", now).put("start", 0).put("text", text))
    }
    private fun point(id: String = "one", quote: String = "牛奶很好喝", start: Int = 0) = JSONObject().put("source", id).put("quote", quote).put("start", start)
    private fun event(id: String = "one") = JSONObject().put("title", "当时谈到牛奶").put("text", "用户表示牛奶很好喝")
        .put("kind", "event").put("tags", JSONArray().put("牛奶")).put("evidence", JSONArray().put(point(id)))
    private fun reply(vararg events: JSONObject) = JSONObject().put("events", JSONArray(events.toList())).put("empty_sources", JSONArray())

    @Test fun poolSwitchStopsInFlightGenerationBeforeUploadAndKeepsTheQueue() = runBlocking {
        source()
        source("other", actor = "b")
        val result = DailyMemoryCollector.collect(store, "a", now,
            beforeSave = { _, _ -> error("a disabled pool must not upload a new batch") }) {
            store.setPool("a", false, now + 1)
            reply(event()).toString()
        }
        assertTrue(result.getBoolean("paused"))
        assertTrue(store.enabled("a"))
        assertNull(store.nextBatch("a", now))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        val pending = store.batches("a", 0).getJSONArray("items").getJSONObject(0)
        assertEquals(0, pending.getInt("attempts"))
        assertTrue(store.collect("a", pending.getString("id"), reply(event())).getBoolean("paused"))
        assertTrue(DailyMemoryCollector.collect(store, "a", now) { error("called model while disabled") }.getBoolean("idle"))
        assertNotNull(store.nextBatch("b", now))
        store.configure("a", 4, false)
        store.activate("a", "Asia/Shanghai", now + 2)
        DailyMemoryStore.install(database.openHelper.writableDatabase)
        assertFalse(DailyMemoryStore(database.openHelper.writableDatabase).poolEnabled("a"))
        store.setPool("a", true, now + 3)
        assertEquals(pending.getString("id"), store.nextBatch("a", now + 4)?.getString("id"))
    }

    @Test fun disabledPoolAcceptsCommittedReplicaAndKeepsItsReviewHistory() {
        source()
        val source = store.source("a", "one")
        store.setPool("a", false, now + 1)
        val packet = JSONObject().put("id", "old").put("day", source.getString("day"))
            .put("sources", JSONArray().put(DailyMemoryCloud.source(source))).put("reply", reply(event()))
        store.receiveBatch("a", packet)
        store.markDraft("a", "old:0", 1, "discarded", JSONObject().put("reason", "已核对"))
        store.receiveBatch("a", packet)
        assertEquals("discarded", store.draft("a", "old:0").getString("state"))
        assertEquals(1, store.pool("a", null, 0).getJSONArray("items").length())
        assertFalse(store.poolEnabled("a"))
    }

    @Test fun bindingBlocksLocalCollectionBeforeTheFirstOwnerRefresh() {
        val db = database.openHelper.writableDatabase
        assertTrue(DailyMemoryCloud.mayWork(db, "a"))
        com.ai.assistance.operit.data.sync.CloudSyncStore(db).apply {
            install()
            bind("a", "subject", "phone")
        }
        assertFalse(DailyMemoryCloud.mayWork(db, "a"))
        assertTrue(DailyMemoryCloud.mayWork(db, "b"))
    }

    @Test fun ignoreOnlyMachineReceiptsAndKeepTheSurroundingWords() {
        val text = "说好明天见<tool_abcd>工具回执</tool_abcd><operit_state_report>状态</operit_state_report>我会记得"
        assertEquals("说好明天见我会记得", DailyMemorySourceFilter.read(text, 0, "", true).spans.joinToString("") { it.text })
        assertTrue(DailyMemorySourceFilter.mechanical("ai", "companion_reading 工具调用回执完成"))
        assertFalse(DailyMemorySourceFilter.mechanical("user", "工具回执完成"))
        assertFalse(DailyMemorySourceFilter.mechanical("assistant", "工具回执完成，我决定明天再看。"))
    }

    @Test fun pureActionReceiptsKeepTheirSourcesWithoutModelCallsOrDrafts() = runBlocking {
        val receipt = JSONObject().put("action_id", "a1").put("version", 1).put("tool", "group_chat")
            .put("status", "completed").put("success", true).put("decision", JSONObject.NULL)
            .put("intention_refs", JSONArray()).put("receipt_locator", JSONObject().put("id", "a1"))
        val raw = receipt.toString()
        store.putSource("a", JSONObject().put("id", "outcome:1").put("chat", "chat-a").put("message", 0)
            .put("generation", 1).put("variant", 0).put("author", "tool_result").put("at", now).put("start", 0).put("text", raw))
        val result = DailyMemoryCollector.collect(store, "a", now) { error("pure receipt reached provider") }
        assertTrue(result.getBoolean("saved"))
        assertEquals(0, result.getInt("draft_count"))
        assertEquals(raw, store.source("a", "outcome:1").getString("text"))
        assertNull(store.nextBatch("a", now))
        assertFalse(DailyMemorySourceFilter.mechanical("user", raw))
        assertFalse(DailyMemorySourceFilter.mechanical("tool_result", receipt.put("decision", "继续核对").toString()))
        receipt.put("decision", JSONObject.NULL).getJSONArray("intention_refs").put(JSONObject().put("id", "x"))
        assertFalse(DailyMemorySourceFilter.mechanical("tool_result", receipt.toString()))
    }

    @Test fun discardBatchesAllowManyDistinctVersionedDraftsButNoBulkPublish() {
        val ids = JSONArray((1..60).map { "draft-$it" })
        ids.put(JSONObject().put("draft_id", "edited").put("expected_version", 3))
        val details = JSONObject().put("decision", "discard").put("reason", "已核对为工具回执").put("draft_ids", ids)
        val batch = DailyMemoryTool.discardRequests(details)
        assertEquals(61, batch.size)
        assertEquals(1, batch.first().getInt("expected_version"))
        assertEquals(3, batch.last().getInt("expected_version"))
        fun rejectedField() = assertThrows(DailyMemoryContract.Issue::class.java) {
            DailyMemoryTool.discardRequests(details)
        }.field
        details.put("decision", "publish")
        assertEquals("decision", rejectedField())
        details.put("decision", "discard")
        ids.put(JSONObject().put("draft_id", "draft-1").put("expected_version", 2))
        assertEquals("draft_ids[61]", rejectedField())
        ids.put(61, JSONObject().put("draft_id", "other"))
        assertEquals("draft_ids[61].expected_version", rejectedField())
        ids.put(61, JSONObject.NULL)
        assertEquals("draft_ids[61]", rejectedField())
    }

    @Test fun ownersCannotReadOrOverwriteEachOthersSources() {
        source()
        assertThrows(IllegalArgumentException::class.java) { store.source("b", "one") }
        assertEquals(0, store.sources("b", null, 0).getJSONArray("items").length())
        assertNotEquals(store.profile("a"), store.profile("b"))
        assertThrows(Exception::class.java) { source(actor = "b", text = "another owner") }
        assertEquals("牛奶很好喝，但预算只剩十块钱。", store.source("a", "one").getString("text"))
    }
    @Test fun interruptedCollectionKeepsSameBatchAndAllCoverage() {
        source(); source("two")
        val batch = requireNotNull(store.nextBatch("a", now))
        val reopened = DailyMemoryStore(database.openHelper.writableDatabase)
        assertEquals(batch.toString(), reopened.nextBatch("a", now).toString())
        assertThrows(IllegalArgumentException::class.java) { store.collect("a", batch.getString("id"), reply(event())) }
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        store.collect("a", batch.getString("id"), reply(event(), event("two")))
        assertEquals(2, store.pool("a", null, 0).getJSONArray("items").length())
        assertNull(store.nextBatch("a", now))
        assertTrue(store.collect("a", batch.getString("id"), reply()).getBoolean("replayed"))
    }
    @Test fun fabricatedQuoteDoesNotAdvanceCollection() {
        source()
        val batch = requireNotNull(store.nextBatch("a", now))
        val falseEvent = event().put("evidence", JSONArray().put(point(quote = "我已经完全耐受了")))
        assertThrows(DailyMemoryContract.Issue::class.java) { store.collect("a", batch.getString("id"), reply(falseEvent)) }
        assertEquals(batch.getString("id"), store.nextBatch("a", now)?.getString("id"))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
    }
    @Test fun helperCorrectsBadEvidenceInTheSameCallWithoutDuplicatingOrPublishing() = runBlocking {
        source()
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) { turns ->
            calls++
            if (calls <= 4) reply(event().put("evidence", JSONArray().put(point(quote = "不在原话中")))).toString()
            else {
                assertTrue(turns.last().second.contains("本批未保存"))
                assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
                reply(event()).toString()
            }
        }
        assertTrue(result.getBoolean("saved")); assertEquals(5, calls)
        val item = store.pool("a", null, 0).getJSONArray("items").getJSONObject(0)
        val draft = store.draft("a", item.getString("id"))
        val evidence = draft.getJSONObject("payload").getJSONArray("evidence").getJSONObject(0)
        assertEquals("user", evidence.getString("author")); assertEquals(now, evidence.getLong("at"))
        assertEquals(0, store.source("a", "one").getJSONArray("already_saved").length())
        assertEquals("pending", draft.getString("state"))
    }
    @Test fun repeatedInvalidHelperReplyStopsWithoutLosingTheOriginalMessage() = runBlocking {
        source()
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            check(++calls <= 9)
            if (calls % 2 == 0) reply(event().put("evidence", JSONArray().put(point(quote = "不存在")))).toString()
            else reply().put("empty_sources", JSONArray().put("one")).toString()
        }
        assertTrue(result.getBoolean("retry_pending"))
        assertEquals(9, calls)
        assertTrue(result.getString("error").contains("empty_sources"))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        assertNull(store.nextBatch("a", now))
        val resumed = DailyMemoryCollector.collect(store, "a", now + 31 * 60_000L) { reply(event()).toString() }
        assertEquals(result.getString("batch"), resumed.getString("batch"))
        assertEquals(1, resumed.getInt("draft_count"))
    }
    @Test fun collectionDoesNotImposeACutoffOnDistinctCorrections() = runBlocking {
        source()
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            check(++calls <= 11)
            if (calls <= 10) reply(event().put("evidence", JSONArray().put(point(quote = "不存在$calls")))).toString()
            else reply(event()).toString()
        }
        assertTrue(result.getBoolean("saved"))
        assertEquals(11, calls)
        assertEquals(1, result.getInt("draft_count"))
    }

    @Test fun cyclingThreeRejectedDraftsDefersTheOriginalBatch() = runBlocking {
        source()
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            check(++calls <= 9)
            reply(event().put("evidence", JSONArray().put(point(quote = "错稿${calls % 3}")))).toString()
        }
        assertTrue(result.getBoolean("retry_pending"))
        assertEquals(9, calls)
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
    }

    @Test fun fiveRejectedDraftsRotateUntilDeferredAndTheOriginalBatchResumesOnce() = runBlocking {
        source()
        source("other", actor = "b")
        val id = requireNotNull(store.nextBatch("a", now)).getString("id")
        var calls = 0
        var uploads = 0
        val failed = DailyMemoryCollector.collect(store, "a", now,
            beforeSave = { _, _ -> error("invalid drafts cannot be uploaded") }) {
            assertTrue(++calls <= 14)
            reply(event().put("private-field-${calls % 5}", "private-value")).toString()
        }
        assertEquals(14, calls)
        assertTrue(failed.getBoolean("retry_pending"))
        assertEquals(id, failed.getString("batch"))
        assertFalse(failed.getString("error").contains("private"))
        val waiting = store.batches("a", 0).getJSONArray("items").getJSONObject(0)
        assertFalse(waiting.getString("error").contains("private"))
        assertEquals(1, waiting.getInt("attempts"))
        assertNull(store.nextBatch("a", now))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        assertTrue(DailyMemoryCollector.collect(store, "b", now) { reply(event("other")).toString() }.getBoolean("saved"))

        val later = now + 31 * 60_000L
        val resumed = DailyMemoryCollector.collect(store, "a", later,
            beforeSave = { _, valid -> uploads++; valid }) { reply(event()).toString() }
        assertEquals(id, resumed.getString("batch"))
        assertEquals(1, uploads)
        assertEquals(1, store.pool("a", null, 0).getJSONArray("items").length())
        assertTrue(DailyMemoryCollector.collect(store, "a", later) { error("already saved") }.getBoolean("idle"))
    }

    @Test fun twoFiveDraftRoundsStillAllowSuccessfulEleventhReply() = runBlocking {
        source()
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            assertTrue(++calls <= 11)
            if (calls == 11) reply(event()).toString()
            else reply(event().put("evidence", JSONArray().put(point(quote = "错引${calls % 5}")))).toString()
        }
        assertEquals(11, calls)
        assertTrue(result.getBoolean("saved"))
        assertEquals(1, result.getInt("draft_count"))
    }

    @Test fun protocolMetadataAndExplanationDoNotMakeTheSameBadJsonNew() = runBlocking {
        source()
        val bad = reply(event().put("evidence", JSONArray().put(point(quote = "错引")))).toString()
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            assertTrue(++calls <= 5)
            "说明$calls\n$bad<meta provider=\"openai:responses_reasoning\">ABC$calls</meta>"
        }
        assertEquals(5, calls)
        assertTrue(result.getBoolean("retry_pending"))
        val later = DailyMemoryCollector.collect(store, "a", now + 31 * 60_000L) {
            assertEquals(6, ++calls)
            "<meta provider=\"gemini:thought_signature\">QUJD</meta>"
        }
        assertEquals(6, calls)
        assertEquals(result.getString("batch"), later.getString("batch"))
        assertTrue(later.getBoolean("retry_pending"))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
    }

    @Test fun hostLocatesUniqueLiteralQuotesWithoutAskingTheModelToCountUtf16() {
        source(text = "😀今天喝牛奶")
        val available = mapOf("one" to store.source("a", "one"))
        val corrected = DailyMemoryContract.points(JSONArray().put(point(quote = "牛奶", start = 3)), available).single()
        val withoutOffset = point(quote = "牛奶").apply { remove("start") }
        assertEquals(5, corrected.start)
        assertEquals(corrected.id, DailyMemoryContract.points(JSONArray().put(withoutOffset), available).single().id)
        assertEquals(corrected.id, DailyMemoryContract.points(JSONArray().put(point(quote = "牛奶", start = 5)), available).single().id)
        assertEquals(0, store.source("a", "one").getJSONArray("already_saved").length())
    }
    @Test fun repeatedQuotesRequireTheSelectedOccurrenceAndCannotBorrowAnotherSource() {
        source(text = "牛奶和牛奶")
        val available = mapOf("one" to store.source("a", "one"))
        assertThrows(DailyMemoryContract.Issue::class.java) {
            DailyMemoryContract.points(JSONArray().put(point(quote = "牛奶", start = 1)), available)
        }
        val first = DailyMemoryContract.points(JSONArray().put(point(quote = "牛奶", start = 0)), available).single()
        val second = DailyMemoryContract.points(JSONArray().put(point(quote = "牛奶", start = 3)), available).single()
        assertNotEquals(first.id, second.id)
        assertThrows(DailyMemoryContract.Issue::class.java) {
            DailyMemoryContract.points(JSONArray().put(point(id = "unread", quote = "牛奶")), available)
        }
    }
    @Test fun obsoleteOffsetBlockResumesOnceButOtherFailuresStayBlocked() = runBlocking {
        source(text = "😀今天喝牛奶")
        val id = requireNotNull(store.nextBatch("a", now)).getString("id")
        repeat(3) { store.failBatch("a", id, "evidence[0]: quote在该来源唯一匹配的位置为start=5（UTF-16），请修正start", now) }
        assertEquals(1, store.status("a").getInt("collection_blocked"))
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            calls++
            reply(event().put("evidence", JSONArray().put(point(quote = "牛奶", start = 3)))).toString()
        }
        assertEquals(1, calls); assertTrue(result.getBoolean("saved"))
        val draftId = store.pool("a", null, 0).getJSONArray("items").getJSONObject(0).getString("id")
        assertEquals(5, store.draft("a", draftId).getJSONObject("payload").getJSONArray("evidence").getJSONObject(0).getInt("start"))
        assertTrue(DailyMemoryCollector.collect(store, "a", now) { error("already collected") }.getBoolean("idle"))
        source("two")
        val other = requireNotNull(store.nextBatch("a", now)).getString("id")
        repeat(3) { store.failBatch("a", other, "quote未出现在该来源", now) }
        assertNull(store.nextBatch("a", now + 99_000_000))
        assertEquals(1, store.status("a").getInt("collection_blocked"))
    }
    @Test fun emptyHelperReplyDefersTheSameBatchWithoutImmediateResubmission() = runBlocking {
        source()
        val id = requireNotNull(store.nextBatch("a", now)).getString("id")
        var calls = 0
        val result = DailyMemoryCollector.collect(store, "a", now) {
            assertEquals(1, ++calls)
            "  <think>无结果</think>  "
        }
        assertTrue(result.getBoolean("retry_pending"))
        assertEquals(id, result.getString("batch"))
        assertNull(store.nextBatch("a", now))
        assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        val resumed = DailyMemoryCollector.collect(store, "a", now + 31 * 60_000L) { reply(event()).toString() }
        assertEquals(id, resumed.getString("batch"))
        assertTrue(resumed.getBoolean("saved"))
        assertEquals(1, store.pool("a", null, 0).getJSONArray("items").length())
    }
    @Test fun providerFailureRetainsCoverageAndStopsAutomaticTokenSpendingUntilExplicitRetry() = runBlocking {
        source()
        var calls = 0
        for (round in 0..2) {
            val result = DailyMemoryCollector.collect(store, "a", now + round * 31 * 60_000L) { calls++; throw java.io.IOException("offline") }
            assertTrue(result.getBoolean("retry_pending"))
            assertEquals(0, store.pool("a", null, 0).getJSONArray("items").length())
        }
        assertEquals(3, calls)
        assertEquals(1, store.status("a").getInt("collection_blocked"))
        assertTrue(DailyMemoryCollector.collect(store, "a", now + 100 * 60_000L) { error("blocked batch called model") }.getBoolean("idle"))
        val id = store.batches("a", 0).getJSONArray("items").getJSONObject(0).getString("id")
        store.retryBatch("a", id)
        assertTrue(DailyMemoryCollector.collect(store, "a", now + 100 * 60_000L) { reply(event()).toString() }.getBoolean("saved"))
        assertEquals(1, store.pool("a", null, 0).getJSONArray("items").length())
    }
    @Test fun cancelledHelperResumesItsDurableBatchWithoutAcknowledgingSources() = runBlocking {
        source()
        val batch = requireNotNull(store.nextBatch("a", now)).getString("id")
        try {
            DailyMemoryCollector.collect(store, "a", now) { throw CancellationException("process stopped") }
            fail("must propagate cancellation")
        } catch (_: CancellationException) { }
        val reopened = DailyMemoryStore(database.openHelper.writableDatabase)
        assertEquals(batch, reopened.nextBatch("a", now)?.getString("id"))
        assertEquals(0, reopened.pool("a", null, 0).getJSONArray("items").length())
        val result = DailyMemoryCollector.collect(reopened, "a", now) { reply(event()).toString() }
        assertEquals(batch, result.getString("batch"))
        assertEquals(1, reopened.pool("a", null, 0).getJSONArray("items").length())
    }
    @Test fun savedPointDoesNotMarkEntireMessageAndRetryDoesNotDuplicate() {
        source()
        val request = JSONObject().put("title", "milk")
        store.prepare("a", "op", request)
        val points = DailyMemoryContract.points(JSONArray().put(point()), mapOf("one" to store.source("a", "one")))
        val result = JSONObject().put("saved", true).put("uuid", "memory").put("version", 1)
        store.finish("a", "op", "memory", 1, points, result)
        store.finish("a", "op", "memory", 1, points, result)
        val marks = store.source("a", "one").getJSONArray("already_saved")
        assertEquals(1, marks.length())
        assertEquals("牛奶很好喝", marks.getJSONObject(0).getString("quote_excerpt"))
        assertEquals("pending", store.source("a", "one").getString("status"))
        assertEquals(1, store.evidenceMarkers("a", "one", 0, 10).length())
        assertEquals(0, store.evidenceMarkers("a", "one", 8, 15).length())
        assertEquals(0, store.evidenceMarkers("b", "one", 0, 10).length())
        assertEquals("saved", store.prepare("a", "op", request).getString("state"))
        assertThrows(IllegalArgumentException::class.java) { store.prepare("a", "op", JSONObject().put("title", "different")) }
    }
    @Test fun rollbackNeverAcknowledgesAnUnsavedPoint() {
        source(); store.prepare("a", "op", JSONObject())
        val points = DailyMemoryContract.points(JSONArray().put(point()), mapOf("one" to store.source("a", "one")))
        assertThrows(IllegalStateException::class.java) { store.transaction {
            store.finish("a", "op", "memory", 1, points, JSONObject().put("saved", true).put("uuid", "memory"))
            error("simulated interrupted transaction")
        } }
        assertEquals("prepared", store.receipt("a", "op").getString("state"))
        assertEquals(0, store.source("a", "one").getJSONArray("already_saved").length())
    }
    @Test fun preparedRequestSurvivesJsonNumberNormalizationAndKeyOrder() {
        store.prepare("a", "number", JSONObject().put("importance", 1.0).put("title", "saved"))
        val persisted = store.operationRequest("a", "number")
        assertEquals("prepared", store.prepare("a", "number", persisted).getString("state"))
        assertEquals("prepared", store.prepare("a", "number", JSONObject().put("title", "saved").put("importance", 1)).getString("state"))
    }
    @Test fun noPhysicalDayOrRetrievalIncrementsEffectiveAge() {
        source(); store.interaction("a", now); store.interaction("a", now + 1000)
        repeat(30) { store.source("a", "one"); store.status("a") }
        assertEquals(1, store.effectiveDays("a"))
        store.interaction("a", now + 40 * 86_400_000L)
        assertEquals(2, store.effectiveDays("a"))
        assertEquals(0, store.effectiveDays("b"))
    }
    @Test fun poolVersionAndSavedReceiptAreRequired() {
        source(); val batch = requireNotNull(store.nextBatch("a", now)); store.collect("a", batch.getString("id"), reply(event()))
        val id = store.pool("a", null, 0).getJSONArray("items").getJSONObject(0).getString("id")
        assertThrows(IllegalArgumentException::class.java) { store.markDraft("a", id, 0, "discarded", JSONObject().put("reason", "old")) }
        assertThrows(IllegalArgumentException::class.java) { store.markDraft("a", id, 1, "published", JSONObject()) }
        store.markDraft("a", id, 1, "deferred", JSONObject().put("reason", "还需核实"), 3)
        assertEquals(2, store.draft("a", id).getInt("version"))
    }
    @Test fun batchesAndPagesAreBounded() {
        repeat(30) { source("s$it", text = "x".repeat(DailyMemoryContract.SOURCE_CHARS)) }
        val batch = requireNotNull(store.nextBatch("a", now))
        assertEquals(3, JSONArray(batch.getString("sources")).length()) // Metadata counts toward the same budget.
        assertEquals(12, store.sources("a", null, 0).getJSONArray("items").length())
        assertEquals(12, store.sources("a", null, 0).getInt("next_offset"))
        assertThrows(DailyMemoryContract.Issue::class.java) { source("too-big", text = "x".repeat(DailyMemoryContract.SOURCE_CHARS + 1)) }
    }
}
