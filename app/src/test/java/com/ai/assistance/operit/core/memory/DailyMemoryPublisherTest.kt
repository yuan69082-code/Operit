package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.companion.SubjectSubmissionForms
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.MemoryProperty
import com.ai.assistance.operit.data.model.MemoryProperty_
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.repository.MemoryHistory
import com.ai.assistance.operit.data.repository.MemoryRepository
import io.objectbox.query.QueryBuilder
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
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryPublisherTest {
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val actor = UUID.randomUUID().toString()
    private lateinit var store: DailyMemoryStore
    private lateinit var publisher: DailyMemoryPublisher
    @Before fun open() {
        AppDatabase.closeDatabase()
        store = DailyMemoryStore(context); store.activate(actor, "Asia/Shanghai", 1_800_000_000_000)
        store.putSource(actor, JSONObject().put("id", "source-$actor").put("chat", "chat-$actor").put("message", 1)
            .put("generation", 1).put("variant", 0).put("author", "user").put("at", 1_800_000_000_000).put("start", 0).put("text", "今天喝了牛奶，味道很好。"))
        publisher = DailyMemoryPublisher(context)
    }
    @After fun close() { ObjectBoxManager.close(store.profile(actor)); AppDatabase.closeDatabase() }
    private fun request(op: String = "save") = JSONObject().put("operation_id", op)
        .put("memory", JSONObject().put("title", "当日喝牛奶").put("text", "用户说今天喝了牛奶，味道很好")
            .put("kind", "event").put("tags", JSONArray().put("牛奶")).put("importance", .6).put("layer", 1).put("protected", false).put("state", "active"))
        .put("evidence", JSONArray().put(JSONObject().put("source", "source-$actor").put("start", 0).put("quote", "今天喝了牛奶，味道很好。")))
        .put("reason", "保存当日事件").put("change", "development")
    private fun repo() = MemoryRepository(context, store.profile(actor))

    @Test fun newPublicationReportsFieldBeforePreparingAnything(): Unit = runBlocking {
        val invalid: List<Pair<String, (JSONObject) -> Unit>> = listOf(
            "memory.importance" to { it.getJSONObject("memory").put("importance", "0.6") },
            "memory.protected" to { it.getJSONObject("memory").put("protected", 0) },
            "memory.protected" to { it.getJSONObject("memory").put("kind", "account") },
            "memory.protected" to { it.getJSONObject("memory").put("kind", "commitment") },
            "memory.tags[1]" to { it.getJSONObject("memory").put("tags", JSONArray().put("牛奶").put(42)) },
            "evidence" to { it.remove("evidence") },
            "evidence[0]" to { it.put("evidence", JSONArray().put("原话")) }
        )
        invalid.forEachIndexed { i, (field, change) ->
            val id = "new-$i"
            val failure = runCatching { publisher.save(actor, request(id).apply(change)) }.exceptionOrNull()
            assertTrue("$field: $failure", failure is DailyMemoryContract.Issue)
            assertEquals(field, (failure as DailyMemoryContract.Issue).field)
            assertFalse(DailyMemoryContract.error(failure).getBoolean("saved"))
            assertFalse(DailyMemoryContract.error(failure).getBoolean("stop_repair"))
            assertEquals("not_prepared", store.receipt(actor, id).getString("status"))
        }
        assertTrue(publisher.save(actor, request("new-0")).getBoolean("saved"))
    }

    @Test fun invalidChangedRequestPreservesPreparedReviewAndSavedReceipts(): Unit = runBlocking {
        for (state in listOf("prepared", "needs_review", "saved")) {
            val id = "receipt-$state"
            val original = request(id)
            if (state == "saved") publisher.save(actor, original) else {
                store.prepare(actor, id, original)
                if (state == "needs_review") store.recoveryNeedsReview(actor, id, "合成待核实")
            }
            val before = store.receipt(actor, id).toString()
            val persisted = store.operationRequest(actor, id).toString()
            for (field in listOf("title", "importance")) {
                val changed = request(id).also { it.getJSONObject("memory").put(field, false) }
                val error = runCatching { publisher.save(actor, changed) }.exceptionOrNull()
                assertTrue("$state/$field: $error", error is IllegalStateException)
                assertTrue(error!!.message.orEmpty().contains("receipt"))
                val diagnostic = DailyMemoryContract.error(error as Exception)
                assertTrue(diagnostic.has("saved") && diagnostic.isNull("saved"))
                assertTrue(diagnostic.getBoolean("stop_repair"))
                assertEquals(before, store.receipt(actor, id).toString())
                assertEquals(persisted, store.operationRequest(actor, id).toString())
            }
            if (state == "saved") assertEquals(store.receipt(actor, id).getJSONObject("result").toString(),
                publisher.save(actor, original).toString())
        }
    }

    @Test fun confirmedUncommittedPublicationCanStillCorrectTheSameId(): Unit = runBlocking {
        val original = request("uncommitted")
        store.prepare(actor, "uncommitted", original)
        store.failedUncommitted(actor, "uncommitted", "合成未提交")
        val invalid = request("uncommitted").also { it.getJSONObject("memory").put("importance", -1) }
        val failure = runCatching { publisher.save(actor, invalid) }.exceptionOrNull()
        assertEquals("memory.importance", (failure as? DailyMemoryContract.Issue)?.field)
        assertEquals("failed_uncommitted", store.receipt(actor, "uncommitted").getString("state"))
        assertTrue(publisher.save(actor, original).getBoolean("saved"))
    }

    @Test fun recordedRequestWithInvalidMetadataStopsUntilTheOriginalTaskIsChecked(): Unit = runBlocking {
        val original = request("recorded")
        original.getJSONObject("memory").put("importance", 2)
        for (prepared in listOf(false, true)) {
            if (prepared) {
                store.prepare(actor, "recorded", original)
                store.failedUncommitted(actor, "recorded", "合成旧操作")
            }
            val before = store.receipt(actor, "recorded").toString()
            val error = runCatching { publisher.saveRecordedRequest(actor, original) }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            val diagnostic = DailyMemoryContract.error(error as Exception)
            assertTrue(diagnostic.has("saved") && diagnostic.isNull("saved"))
            assertTrue(diagnostic.getBoolean("stop_repair"))
            assertEquals(before, store.receipt(actor, "recorded").toString())
        }
    }

    private fun updateForm(id: String, owner: String = actor) = SubjectSubmissionForms.prepare(
        context, owner, "chat-$owner", AITool("companion_memory", listOf(
            ToolParameter("action", "form"), ToolParameter("operation", "update"), ToolParameter("id", id)
        ))
    ).getJSONObject("template")

    @Test fun updateFormCarriesOnlyWritableFieldsOfTheVerifiedQuote(): Unit = runBlocking {
        val saved = publisher.save(actor, request())
        val id = saved.getString("uuid")
        val form = updateForm(id)
        val point = form.getJSONArray("evidence").getJSONObject(0)
        assertEquals(setOf("source", "start", "quote"), point.keys().asSequence().toSet())
        assertEquals("source-$actor", point.getString("source"))
        assertEquals(0, point.getInt("start"))
        assertEquals("今天喝了牛奶，味道很好。", point.getString("quote"))
        form.getJSONObject("memory").put("protected", true)
        val changed = publisher.save(actor, form.put("reason", "保护这条记忆"))
        assertEquals(id, changed.getString("uuid"))
        assertEquals(2, changed.getInt("version"))
        assertThrows(IllegalArgumentException::class.java) { updateForm(id, "other-$actor") }
    }

    @Test fun ambiguousEvidenceIsNotSelectedAndInvalidSourcesStayRejected(): Unit = runBlocking {
        val data = request()
        data.getJSONArray("evidence").put(quote(2, "是今天喝的牛奶。"))
        val id = publisher.save(actor, data).getString("uuid")
        assertTrue(updateForm(id).getJSONArray("evidence").getJSONObject(0).isNull("source"))
        val invalid = assertThrows(DailyMemoryContract.Issue::class.java) { store.source(actor, id) }
        val foreign = assertThrows(DailyMemoryContract.Issue::class.java) { store.source("other-$actor", "source-$actor") }
        assertEquals("source", DailyMemoryContract.error(invalid).getString("field"))
        assertEquals(invalid.message, foreign.message)
    }

    private fun quote(message: Long, text: String, start: Int = 0, author: String = "assistant"): JSONObject {
        val id = "source-$actor-$message-$start"
        store.putSource(actor, JSONObject().put("id", id).put("chat", "chat-$actor").put("message", message)
            .put("generation", 1).put("variant", 0).put("author", author).put("at", 1_800_000_000_000L + message)
            .put("start", start).put("text", text))
        return JSONObject().put("source", id).put("start", 0).put("quote", text)
    }

    private fun pattern(op: String, vararg quotes: JSONObject) = request(op).apply {
        getJSONObject("memory").put("title", "我何时想散步").put("text", "我可能喜欢雨后散步")
            .put("kind", "interpretation").put("state", "uncertain").put("tags", JSONArray().put("散步"))
        put("reflection", JSONObject().put("type", "pattern").put("check", "晴天我也会想去吗？"))
        put("evidence", JSONArray(quotes.toList()))
        put("reason", "根据两次原话提出待核实的猜想")
    }

    @Test fun reflectionKeepsItsOriginalInterpretationAndEvidenceAfterRevision(): Unit = runBlocking {
        val first = quote(2, "雨停了，我想去散步。")
        val second = quote(3, "又下过雨了，我想去外面走走。")
        val saved = publisher.save(actor, pattern("initial", first, second))
        val id = saved.getString("uuid")
        val record = requireNotNull(store.record(actor, id))
        assertEquals("interpretation", record.getString("kind"))
        assertEquals("uncertain", record.getString("state"))
        assertEquals(1, record.getInt("version"))
        val original = requireNotNull(repo().findMemoryByUuid(id)).content
        assertTrue(original.contains("我可能喜欢雨后散步"))
        assertTrue(original.contains("晴天我也会想去吗？"))

        val third = quote(4, "今天大晴天，我也想去散步。")
        val revision = pattern("revised", first, second, third).put("target_uuid", id).put("expected_version", 1)
        revision.getJSONObject("memory").put("text", "我在晴天也想散步，天气可能不重要")
        revision.getJSONObject("reflection").put("check", "下次留意我想散步的时间")
        val updated = DailyMemoryPublisher(context).save(actor, revision)
        assertEquals(id, updated.getString("uuid"))
        assertEquals(2, updated.getInt("version"))
        assertTrue(requireNotNull(repo().findMemoryByUuid(id)).content.contains("天气可能不重要"))
        val past = repo().dailyHistory(id, 0, 1).getJSONArray("items").getJSONObject(0)
        assertEquals(1, past.getInt("version"))
        assertEquals(original, past.getString("content"))
        val evidence = past.getJSONArray("evidence")
        assertEquals(2, evidence.length())
        assertEquals(setOf(first.getString("source"), second.getString("source")),
            (0 until evidence.length()).map { evidence.getJSONObject(it).getString("source") }.toSet())
        assertEquals(1, store.receipt(actor, "initial").getJSONObject("result").getInt("version"))
        for (point in listOf(first, second, third)) {
            assertEquals(point.getString("quote"), store.source(actor, point.getString("source")).getString("text"))
        }
    }

    @Test fun twoChunksOfOneMessageOrADreamCannotEstablishARealPattern(): Unit = runBlocking {
        val first = quote(2, "雨停了。")
        val secondChunk = quote(2, "我想去散步。", start = 4)
        val dream = quote(3, "梦里又在雨后散步。", author = "dream")
        for ((op, other) in listOf("split" to secondChunk, "dream" to dream)) {
            try {
                publisher.save(actor, pattern(op, first, other))
                fail("accepted $op as two actual messages")
            } catch (_: IllegalArgumentException) { }
            assertNotEquals("saved", store.receipt(actor, op).optString("state"))
        }
        assertTrue(repo().findMemoriesByTitle("我何时想散步").isEmpty())
        for (point in listOf(first, secondChunk, dream)) {
            assertEquals(0, store.source(actor, point.getString("source")).getJSONArray("already_saved").length())
        }
    }

    @Test fun reorderedEvidenceAndANewReasonDoNotRepublishTheSameReflection(): Unit = runBlocking {
        val first = quote(2, "雨停了，我想去散步。")
        val second = quote(3, "又下过雨了，我想去外面走走。")
        val saved = publisher.save(actor, pattern("initial", first, second))
        val id = saved.getString("uuid")
        val replay = pattern("recheck", second, first).put("reason", "复查同一组原话")
        val result = DailyMemoryPublisher(context).save(actor, replay)
        assertTrue(result.getBoolean("saved"))
        assertTrue(result.getBoolean("unchanged"))
        assertEquals("initial", result.getString("receipt"))
        assertEquals(id, result.getString("uuid"))
        assertEquals(1, result.getInt("version"))
        assertEquals(1, repo().findMemoriesByTitle("我何时想散步").size)
        assertEquals(1, MemoryHistory.version(requireNotNull(repo().findMemoryByUuid(id))))
        assertEquals(0, repo().dailyHistory(id, 0).getInt("total"))
        for (point in listOf(first, second)) {
            val markers = store.source(actor, point.getString("source")).getJSONArray("already_saved")
            assertEquals(1, markers.length())
            assertEquals("initial", markers.getJSONObject(0).getString("receipt"))
        }
    }

    @Test fun publicationThenInterruptedPoolAcknowledgementContinuesWithoutAnotherWrite(): Unit = runBlocking {
        val batch = requireNotNull(store.nextBatch(actor, 1_800_000_000_000)).getString("id")
        val payload = request().getJSONObject("memory")
        store.collect(actor, batch, JSONObject().put("events", JSONArray().put(JSONObject().put("title", payload.getString("title"))
            .put("text", payload.getString("text")).put("kind", "event").put("tags", payload.getJSONArray("tags"))
            .put("evidence", request().getJSONArray("evidence")))).put("empty_sources", JSONArray()))
        val draft = store.pool(actor, null, 0).getJSONArray("items").getJSONObject(0)
        val saved = publisher.save(actor, request())
        assertEquals("pending", store.draft(actor, draft.getString("id")).getString("state"))
        val review = DailyMemoryReview(context)
        val decision = JSONObject().put("draft_id", draft.getString("id")).put("expected_version", 1)
            .put("decision", "publish").put("reason", "重启后核对原成功回执").put("operations", JSONArray().put("save"))
        review.decide(actor, decision); review.decide(actor, decision)
        assertEquals("published", store.draft(actor, draft.getString("id")).getString("state"))
        assertEquals(1, repo().findMemoriesByTitle("当日喝牛奶").size)
        assertEquals(saved.getInt("version"), MemoryHistory.version(repo().findMemoryByUuid(saved.getString("uuid"))!!))
    }

    @Test fun successfulRetryKeepsUuidVersionAndPoint(): Unit = runBlocking {
        val request = request()
        val first = publisher.save(actor, request)
        val again = DailyMemoryPublisher(context).save(actor, request)
        assertEquals(first.toString(), again.toString())
        assertEquals(1, repo().findMemoriesByTitle("当日喝牛奶").size)
        assertEquals(1, store.source(actor, "source-$actor").getJSONArray("already_saved").length())
    }

    @Test fun restartAfterFormalCommitRepairsOnlyMissingIndexAndAcknowledgement(): Unit = runBlocking {
        val request = request()
        val first = publisher.save(actor, request)
        val key = "daily:" + DailyMemoryContract.hash("$actor:save")
        val properties = ObjectBoxManager.get(context, store.profile(actor)).boxFor(MemoryProperty::class.java)
        val receipt = properties.query(MemoryProperty_.key.equal("continuity:batch:$key", QueryBuilder.StringOrder.CASE_SENSITIVE))
            .build().use { it.findUnique() }!!
        receipt.value = JSONObject(receipt.value).put("index_ready", false).toString(); properties.put(receipt)
        // Durable state left by a crash before the second store's acknowledgement.
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        db.execSQL("UPDATE dm_operation SET state='prepared',result='' WHERE actor=?", arrayOf(actor))
        db.execSQL("DELETE FROM dm_point WHERE actor=?", arrayOf(actor))
        db.execSQL("DELETE FROM dm_record WHERE actor=?", arrayOf(actor))
        val recovered = DailyMemoryPublisher(context).save(actor, request)
        assertEquals(first.getString("uuid"), recovered.getString("uuid"))
        assertEquals(1, recovered.getInt("version"))
        assertTrue(recovered.getBoolean("index_ready"))
        assertEquals(1, repo().findMemoriesByTitle("当日喝牛奶").size)
        assertEquals(1, store.source(actor, "source-$actor").getJSONArray("already_saved").length())
    }

    @Test fun staleVersionCanBeCorrectedInSameOperationWithoutTouchingCurrentMemory(): Unit = runBlocking {
        val first = publisher.save(actor, request())
        val update = request("update").put("target_uuid", first.getString("uuid")).put("expected_version", 8)
        update.getJSONObject("memory").put("text", "澄清为当时的感受，不推断身体耐受性")
        try { publisher.save(actor, update); fail("stale version") } catch (_: IllegalArgumentException) { }
        assertEquals("failed_uncommitted", store.receipt(actor, "update").getString("state"))
        assertEquals(1, MemoryHistory.version(repo().findMemoryByUuid(first.getString("uuid"))!!))
        update.put("expected_version", 1)
        val corrected = publisher.save(actor, update)
        assertEquals(first.getString("uuid"), corrected.getString("uuid"))
        assertEquals(2, corrected.getInt("version"))
        assertEquals(1, repo().dailyHistory(first.getString("uuid"), 0).getJSONArray("items").length())
    }

    @Test fun historicalReceiptKeepsItsOriginalVersionAfterAnotherUpdate(): Unit = runBlocking {
        val initial = request()
        val first = publisher.save(actor, initial)
        val next = request("next").put("target_uuid", first.getString("uuid")).put("expected_version", 1)
        next.getJSONObject("memory").put("text", "第二次核对后的说明")
        publisher.save(actor, next)
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        db.execSQL("UPDATE dm_operation SET state='prepared',result='' WHERE actor=? AND id='save'", arrayOf(actor))
        val recovered = publisher.save(actor, initial)
        assertEquals(1, recovered.getInt("version"))
        assertEquals(2, store.record(actor, first.getString("uuid"))!!.getInt("version"))
        assertEquals(2, store.source(actor, "source-$actor").getJSONArray("already_saved").getJSONObject(0).getInt("version"))
        assertEquals("第二次核对后的说明", repo().findMemoryByUuid(first.getString("uuid"))!!.content)
    }

    @Test fun protectionOnlyChangeAlsoCreatesAnAuditableVersion(): Unit = runBlocking {
        val first = publisher.save(actor, request())
        val next = request("protect").put("target_uuid", first.getString("uuid")).put("expected_version", 1)
        next.getJSONObject("memory").put("protected", true)
        val changed = publisher.save(actor, next)
        assertEquals(2, changed.getInt("version"))
        val row = repo().findMemoryByUuid(first.getString("uuid"))!!
        assertEquals("false", repo().dailyHistory(row.uuid, 0).getJSONArray("items").getJSONObject(0).getJSONObject("daily_metadata").getString("daily:protected"))
        assertEquals("true", row.properties.single { it.key == "daily:protected" }.value)
    }
}
