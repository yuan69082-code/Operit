package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.db.ObjectBoxManager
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
import java.time.Instant
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryTransferRecoveryTest {
    private val actor = UUID.randomUUID().toString()
    private val context get() = RuntimeEnvironment.getApplication() as Application
    private val db get() = AppDatabase.getDatabase(context).openHelper.writableDatabase
    private val transfer by lazy { DailyMemoryTransfer(context) }
    private val markdown = "---\nid: blue\ncreated: 2015-07-06\n---\n下班过桥取蓝伞，店家改了关门时间。"
    private val source = "ob:umbrella"
    private fun ob() = DailyMemoryTransfer.obRecord("buckets/blue.md", markdown, "Asia/Shanghai")

    @Before fun open() {
        AppDatabase.closeDatabase()
        DailyMemoryStore(db).activate(actor, "Asia/Shanghai", 1_800_000_000_000L)
    }

    @After fun close() {
        ObjectBoxManager.close(DailyMemoryStore(db).profile(actor))
        AppDatabase.closeDatabase()
    }

    private fun state(job: String) = transfer.status(actor).getJSONArray("items").let { page ->
        (0 until page.length()).map { page.getJSONObject(it) }.single { it.getString("id") == job }.getString("state")
    }

    @Test fun dateOnlyRetryKeepsTheOriginalIdentityAndArchive(): Unit = runBlocking {
        val old = transfer.begin(actor, source)
        val original = ob().apply { remove("date_precision"); put("createdAt", 0L) }
        val id = transfer.stage(actor, old, source, original)
        transfer.failed(actor, old, "下一项正文为空")
        val retry = transfer.begin(actor, source)
        assertEquals(id, transfer.stage(actor, retry, source, ob()))
        transfer.ready(actor, retry)
        assertEquals("ready", state(retry))
        val expected = Instant.parse("2015-07-05T16:00:00Z").toEpochMilli()
        assertEquals(expected, transfer.items(actor, retry, 0).getJSONArray("items").getJSONObject(0).getLong("at"))
        assertEquals(original.toString(), transfer.original(actor, id, 0).getString("original_fragment"))
        transfer.adopt(actor, retry)
        assertTrue(transfer.tick(actor))
        assertFalse(transfer.tick(actor))
        assertEquals("done", state(retry))
        val duplicate = transfer.begin(actor, source)
        assertEquals(id, transfer.stage(actor, duplicate, source, ob()))
        transfer.ready(actor, duplicate)
        assertEquals("already_imported", state(duplicate))
        assertEquals(1, transfer.extras(actor, id, "mapping", 0).getJSONArray("items").length())
        assertNull(DailyMemoryStore(db).nextBatch(actor, 1_800_000_000_000L))
    }

    @Test fun onlyReverifiedLegacyRowsMoveAfterInterruption() {
        val profile = "operit:old"
        fun item(id: String) = JSONObject().put("uuid", id).put("content", "过桥取蓝伞")
        val old = transfer.begin(actor, profile)
        val id = transfer.stage(actor, old, profile, item("a"))
        transfer.stage(actor, old, profile, item("b"))
        transfer.failed(actor, old, "中断")
        // Simulate a previous process that never reached ready() or failed().
        db.execSQL("UPDATE dm_transfer_job SET state='staging' WHERE actor=? AND id=?", arrayOf<Any>(actor, old))
        val retry = transfer.begin(actor, profile)
        assertEquals(id, transfer.stage(actor, retry, profile, item("a")))
        transfer.ready(actor, retry)
        assertEquals("ready", state(retry))
        assertEquals("failed", state(old))
        assertEquals("b", transfer.items(actor, old, 0).getJSONArray("items").getJSONObject(0).getString("origin"))
        assertEquals("a", transfer.items(actor, retry, 0).getJSONArray("items").getJSONObject(0).getString("origin"))
    }

    @Test fun liveReaderAndOwnedBatchesKeepTheirCheckpoints() {
        val owner = transfer.begin(actor, source)
        val id = transfer.stage(actor, owner, source, ob())
        fun duplicate() {
            val other = DailyMemoryTransfer(context)
            val job = other.begin(actor, source)
            assertEquals(id, other.stage(actor, job, source, ob()))
            other.ready(actor, job)
            assertEquals("in_previous_batch", state(job))
            assertEquals(1, transfer.items(actor, owner, 0).getJSONArray("items").length())
        }
        duplicate()
        transfer.ready(actor, owner)
        duplicate()
        transfer.adopt(actor, owner)
        duplicate()
        transfer.pause(actor, owner)
        duplicate()
        assertEquals("paused", state(owner))
        val empty = transfer.begin(actor, source)
        transfer.ready(actor, empty)
        assertEquals("empty", state(empty))
    }

    @Test fun recoveredItemContinuesFromItsSavedFragment(): Unit = runBlocking {
        val raw = JSONObject().put("uuid", "long").put("content", "蓝伞".repeat(1200))
        val profile = "operit:old"
        val owner = transfer.begin(actor, profile)
        val id = transfer.stage(actor, owner, profile, raw)
        transfer.ready(actor, owner)
        transfer.adopt(actor, owner)
        assertTrue(transfer.tick(actor))
        val first = transfer.extras(actor, id, "mapping", 0).getJSONArray("items").getJSONObject(0).getString("fragment")
        db.execSQL("UPDATE dm_transfer_job SET state='failed' WHERE actor=? AND id=?", arrayOf<Any>(actor, owner))
        val retry = transfer.begin(actor, profile)
        assertEquals(id, transfer.stage(actor, retry, profile, raw))
        transfer.ready(actor, retry)
        assertEquals(1800, transfer.items(actor, retry, 0).getJSONArray("items").getJSONObject(0).getInt("position"))
        transfer.adopt(actor, retry)
        assertTrue(transfer.tick(actor))
        assertFalse(transfer.tick(actor))
        val mappings = transfer.extras(actor, id, "mapping", 0).getJSONArray("items")
        assertEquals(2, mappings.length())
        assertEquals(first, mappings.getJSONObject(0).getString("fragment"))
        assertEquals(1800, JSONObject(mappings.getJSONObject(1).getString("fragment")).getInt("start"))
    }
}
