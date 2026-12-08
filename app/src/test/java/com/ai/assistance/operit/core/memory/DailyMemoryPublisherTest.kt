package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.model.MemoryProperty
import com.ai.assistance.operit.data.model.MemoryProperty_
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
