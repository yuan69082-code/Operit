package com.ai.assistance.operit.core.companion

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DreamArchiveBrowseTest {
    @Test fun legacyMissingDateKeepsCardsAndDetailReadable() {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val archive = DreamArchive(context)
        val role = "missing-date-dream-test"
        val id = "undated-dream"
        store.activityWrite(role, "dream_process", id, "private") {
            JSONObject().put("id", id).put("parent", "private").put("owner", role).put("status", "completed")
        }

        val page = archive.userBrowsePage(archive.openUserBrowse(role), 0)
        assertEquals(0L, page.getJSONArray("items").getJSONObject(0).getLong("at"))
        assertEquals(0L, archive.page(role, 0).getJSONArray("items").getJSONObject(0).getLong("at"))
        assertEquals(0L, checkNotNull(archive.detail(role, "dream_process", id)).getLong("at"))
    }

    @Test fun openingASecondPageSurvivesInsertionAndSyncReplacement() {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val archive = DreamArchive(context)
        val role = "archive-test-a"
        val other = "archive-test-b"
        fun put(owner: String, id: String, at: Long) {
            store.activityWrite(owner, "dream_process", id, "private") {
                JSONObject().put("owner", owner).put("id", id).put("parent", "private")
                    .put("at", at).put("version", 1).put("status", "resume_claimed")
            }
        }
        fun ids(page: JSONObject) = page.getJSONArray("items").let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }
        }

        for (index in 1..12) put(role, "dream-$index", 1000L + index)
        put(other, "dream-3", 7000L)
        val browse = archive.openUserBrowse(role)
        val first = archive.userBrowsePage(browse, 0)
        assertEquals((12 downTo 5).map { "dream-$it" }, ids(first))
        assertEquals(8, first.getInt("next_offset"))

        put(role, "dream-new", 8000L)
        // Receiving a revised dream can replace its rowid without changing its original date.
        val revised = checkNotNull(store.activityRead(role, "dream_process", "dream-3"))
            .put("status", "completed").put("version", 2)
        val file = File(context.filesDir, "companion/internal-state-history.sqlite")
        SQLiteDatabase.openDatabase(file.path, null, 0).use { db ->
            db.execSQL("INSERT OR REPLACE INTO category_current(scope,kind,id,parent,payload) VALUES(?,?,?,?,?)",
                arrayOf(SubjectStateBoundary.scope(role, "internal-state"), "dream_process", "dream-3", "private", revised.toString()))
        }

        val older = archive.userBrowsePage(browse, first.getInt("next_offset"))
        assertEquals(listOf("dream-4", "dream-3", "dream-2", "dream-1"), ids(older))
        assertTrue(older.isNull("next_offset"))
        val changed = older.getJSONArray("items").getJSONObject(1)
        assertEquals(1003L, changed.getLong("at"))
        assertEquals("completed", changed.getString("status"))
        assertEquals(ids(first), ids(archive.userBrowsePage(browse, 0)))
        assertEquals(listOf("dream-new", "dream-12"), ids(archive.userBrowsePage(archive.openUserBrowse(role), 0)).take(2))
        assertEquals(listOf("dream-3"), ids(archive.userBrowsePage(archive.openUserBrowse(other), 0)))
    }
    @Test fun dateFilterIncludesDreamsInOlderPagesAndExcludesTheFollowingMidnight() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val archive = DreamArchive(context)
        val role = "date-filter-dream-test"
        fun save(id: String, time: Long) {
            store.activityWrite(role, "dream_process", id, "private") {
                JSONObject().put("id", id).put("parent", "private").put("owner", role)
                    .put("at", time).put("status", "completed")
            }
        }
        save("target-day", 1500L)
        repeat(12) { save("next-day-$it", 2000L + it) }
        val browse = archive.openUserBrowse(role)
        val date = archive.filterUserBrowse(browse, 1000L, 2000L)
        val rows = archive.userBrowsePage(date, 0).getJSONArray("items")
        assertEquals(1, rows.length())
        assertEquals("target-day", rows.getJSONObject(0).getString("id"))
    }

    @Test fun theCommittedTwentyFirstStepCanBeOpenedAndPartialStepsDoNotCount() {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val archive = DreamArchive(context)
        val role = "segment-tail-dream-test"
        val id = "synthetic-dream"
        store.activityWrite(role, "dream_process", id, "private") {
            JSONObject().put("id", id).put("parent", "private").put("owner", role).put("at", 100L)
                .put("status", "completed").put("next_step", 19)
        }
        fun step(index: Int, status: String) {
            val stepId = "$id:$index"
            store.activityWrite(role, "dream_step", stepId, id) {
                JSONObject().put("id", stepId).put("parent", id).put("owner", role).put("at", 100L + index)
                    .put("status", status).put("actor", "environment").put("text", "场景 $index")
            }
        }
        fun detail() = checkNotNull(archive.detail(role, "dream_process", id))
        fun card() = archive.userBrowsePage(archive.openUserBrowse(role), 0).getJSONArray("items").getJSONObject(0)

        repeat(19) { step(it, "completed") }
        step(19, "partial")
        assertEquals(9, card().getInt("subject_turns"))
        assertEquals(9, detail().getInt("subject_turns"))
        step(19, "completed")
        assertEquals(10, card().getInt("subject_turns"))
        assertEquals(10, detail().getInt("subject_turns"))
        assertEquals(10, archive.page(role, 0).getJSONArray("items").getJSONObject(0).getInt("subject_turns"))
        step(20, "partial")
        assertTrue(detail().isNull("next_segment_offset"))
        step(20, "completed")
        val first = detail()
        assertEquals(20, first.getJSONArray("segments").length())
        assertEquals(20, first.getInt("next_segment_offset"))
        val next = checkNotNull(archive.detail(role, "dream_process", id, first.getInt("next_segment_offset")))
        assertEquals("场景 20", next.getJSONArray("segments").getJSONObject(0).getString("text"))
        assertEquals("场景 0", archive.userBrowsePage(archive.openUserBrowse(role), 0)
            .getJSONArray("items").getJSONObject(0).getString("first_scene"))
    }

}
