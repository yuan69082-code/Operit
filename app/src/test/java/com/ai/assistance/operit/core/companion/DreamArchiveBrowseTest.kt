package com.ai.assistance.operit.core.companion

import android.app.Application
import android.database.sqlite.SQLiteDatabase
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
        assertEquals(listOf("dream-3", "dream-new"), ids(archive.userBrowsePage(archive.openUserBrowse(role), 0)).take(2))
        assertEquals(listOf("dream-3"), ids(archive.userBrowsePage(archive.openUserBrowse(other), 0)))
    }
}
