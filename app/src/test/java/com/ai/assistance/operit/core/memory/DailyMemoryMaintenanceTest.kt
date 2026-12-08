package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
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

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryMaintenanceTest {
    private lateinit var database: AppDatabase
    private lateinit var store: DailyMemoryStore
    private lateinit var maintenance: DailyMemoryMaintenance
    private val db get() = database.openHelper.writableDatabase
    private val context get() = RuntimeEnvironment.getApplication()
    private val now = 1_800_000_000_000L
    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(db); store = DailyMemoryStore(db); maintenance = DailyMemoryMaintenance(db)
        store.activate("a", "Asia/Shanghai", now)
    }
    @After fun close() = database.close()
    private fun record(id: String = "one", protected: Boolean = false, importance: Double = 0.3, version: Int = 1) {
        DailyMemoryIndex(db).put("a", id, version, id, "过去的事", emptyList(), "event", now, now, "", null, JSONArray())
        store.registerRecord("a", id, version, JSONObject().put("title", id).put("kind", "event").put("layer", 1)
            .put("importance", importance).put("protected", protected).put("state", "active"), now, "op:$id", now)
    }
    private fun interact(days: Int) = repeat(days) { store.interaction("a", now + it * 86_400_000L) }
    private fun first() = maintenance.status("a", 0).getJSONArray("items").getJSONObject(0)
    @Test fun halfAYearOfAbsenceDoesNotAgeMemoryButThreeDistinctInteractionDaysDo() {
        record()
        assertNull(maintenance.next("a", "chat", now + 180 * 86_400_000L))
        repeat(100) { store.interaction("a", now + it) }
        assertEquals(1, store.effectiveDays("a"))
        assertNull(maintenance.next("a", "chat", now + 180 * 86_400_000L))
        interact(3)
        assertNotNull(maintenance.next("a", "chat", now + 180 * 86_400_000L))
        assertEquals(0.3, store.record("a", "one")!!.getDouble("importance"), 0.0)
    }
    @Test fun importantAndProtectedMemoriesCannotBeArchivedByReview() = runBlocking {
        record(protected = true); interact(3); maintenance.next("a", "chat", now)
        var rejected = false
        try { maintenance.decide(context, "a", first().getString("id"), JSONObject().put("expected_version", 1).put("decision", "archive").put("reason", "过了很久")) }
        catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        assertEquals("active", store.record("a", "one")!!.getString("retention"))
    }
    @Test fun unchangedMemoriesAreKeptOnceAndCannotCauseAnUnboundedBackgroundLoop() = runBlocking {
        repeat(4) { record("memory:$it") }; interact(3)
        repeat(3) {
            assertNotNull(maintenance.next("a", "chat", now))
            val id = maintenance.status("a", 0).getJSONArray("items").let { rows ->
                (0 until rows.length()).map { rows.getJSONObject(it) }
                    .first { it.getString("state") == "running" }.getString("id")
            }
            val choice = JSONObject().put("expected_version", 1).put("decision", "keep").put("reason", "目前仍有用")
            val result = maintenance.decide(context, "a", id, choice)
            assertEquals(result.toString(), maintenance.decide(context, "a", id, choice).toString())
        }
        assertNull(maintenance.next("a", "chat", now + 90 * 86_400_000L))
        assertEquals(4, db.query("SELECT count(*) FROM dm_record").use { it.moveToFirst(); it.getInt(0) })
    }
    @Test fun aLateCompletionCannotCloseTheResumedTask() {
        record(); interact(3)
        val old = requireNotNull(maintenance.next("a", "chat", now))
        maintenance.recover("a")
        val current = requireNotNull(maintenance.next("a", "chat", now))
        assertNotEquals(old.id, current.id)
        maintenance.finish("a", old.id, "completed", now)
        assertEquals("running", first().getString("state"))
    }
}
