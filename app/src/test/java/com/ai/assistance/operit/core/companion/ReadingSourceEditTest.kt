package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ReadingSourceEditTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun archive(role: String, enabled: Boolean) {
        assertTrue(CompanionStore(context).preferences.edit().putBoolean("internal_state:$role", enabled).commit())
    }

    private fun both(check: (ReadingRoom, String, Boolean) -> Unit) {
        for (archived in listOf(false, true)) {
            val role = UUID.randomUUID().toString()
            archive(role, archived)
            val room = ReadingRoom(context, role)
            assertEquals(archived, room.usesArchive)
            check(room, role, archived)
        }
    }

    @Test fun editingPausedSourceAndTogglingFromOldListRespectLatestFields() = both { room, role, archived ->
        val item = room.editSource(null, "原题", "topic", "星空", 3)
        val id = item.getString("id")
        assertTrue(item.getBoolean("enabled"))
        assertEquals(id, room.due().single().getString("id"))
        val otherWindow = ReadingRoom(context, role)
        otherWindow.setSourceEnabled(id, false)
        val edited = room.editSource(id, "新题", "topic", "冬季星空", 9)
        assertFalse(edited.getBoolean("enabled"))
        assertTrue(otherWindow.due().isEmpty())
        otherWindow.setSourceEnabled(item.getString("id"), true)
        val latest = ReadingRoom(context, role).due().single()
        assertTrue(latest.getBoolean("enabled"))
        assertEquals("新题", latest.getString("title"))
        assertEquals("冬季星空", latest.getString("address"))
        assertEquals(9, latest.getInt("hours"))
        val versions = room.versions(id, "source")
        assertEquals(if (archived) 4 else 0, versions.getInt("history_total"))
        if (archived) {
            val saved = versions.getJSONArray("history").getJSONObject(1).getJSONObject("record")
            assertEquals("新题", saved.getString("title"))
            assertFalse(saved.getBoolean("enabled"))
        }
    }

    @Test fun unchangedSaveAndRepeatedPauseDoNotCreateAnotherVersion() = both { room, role, archived ->
        val old = room.saveSource(null, "旧题", "topic", "极光", 4, false, actor = role)
        val id = old.getString("id")
        room.editSource(id, "旧题", "topic", "极光", 4)
        room.setSourceEnabled(id, false)
        val saved = room.source(id)
        assertFalse(saved.getBoolean("enabled"))
        if (archived) {
            assertEquals(role, saved.getString("updated_by"))
            assertEquals(1, room.versions(id, "source").getInt("history_total"))
        }
        val explicit = room.saveSource(id, "旧题", "topic", "极光", 4, true, actor = role)
        assertTrue(explicit.getBoolean("enabled"))
        if (archived) assertEquals(role, explicit.getString("updated_by"))
    }

    @Test fun checksProgressOriginAndValidationSurviveEditing() = both { room, role, archived ->
        val origin = "chat:2026-12-24"
        val id = room.saveSource(null, "旧题", "topic", "天文", 3, false, origin, role).getString("id")
        room.progress(id, "看到第二章")
        room.checked(id)
        val before = room.source(id)
        assertThrows(IllegalArgumentException::class.java) { room.editSource(id, "坏数据", "topic", "29.12345", 9) }
        assertThrows(IllegalArgumentException::class.java) { room.editSource(id, "坏数据", "topic", "星系", 0) }
        assertEquals("旧题", room.source(id).getString("title"))
        assertFalse(room.editSource(id, "新题", "topic", "星系", 9).getBoolean("enabled"))
        val saved = room.setSourceEnabled(id, true)
        assertEquals(origin, saved.getString("parent"))
        assertEquals("看到第二章", saved.getString("progress"))
        assertEquals(before.getLong("progress_at"), saved.getLong("progress_at"))
        assertEquals(before.getLong("checked"), saved.getLong("checked"))
        assertTrue(room.due().isEmpty())
        if (archived) {
            assertEquals("user", saved.getString("updated_by"))
            assertEquals(5, room.versions(id, "source").getInt("history_total"))
        }
    }

    @Test fun changesByIdAndParentStayWithinRole() = both { room, _, archived ->
        val parent = room.editSource(null, "原题", "topic", "天空", 2).getString("id")
        val child = room.saveSource(null, "延伸", "topic", "深空", 4, false, parent).getString("id")
        val otherRole = UUID.randomUUID().toString()
        archive(otherRole, archived)
        val other = ReadingRoom(context, otherRole)
        assertThrows(IllegalArgumentException::class.java) { other.setSourceEnabled(child, true) }
        assertThrows(IllegalArgumentException::class.java) { other.editSource(child, "改题", "topic", "火星", 3) }
        assertThrows(IllegalArgumentException::class.java) { other.saveSource(null, "延伸", "topic", "恒星", 3, true, parent) }
        assertTrue(other.sources().isEmpty())
        assertFalse(room.source(child).getBoolean("enabled"))
        assertEquals("延伸", room.source(child).getString("title"))
        assertEquals(parent, room.editSource(child, "改题", "topic", "太阳系", 5).getString("parent"))
    }

    @Test fun sameSourceConcurrentEditAndPauseBothPersist() = both { room, role, archived ->
        val id = room.editSource(null, "原题", "topic", "星空", 3).getString("id")
        val other = ReadingRoom(context, role)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val edit = executor.submit { start.await(); room.editSource(id, "新题", "topic", "行星", 6) }
            val pause = executor.submit { start.await(); other.setSourceEnabled(id, false) }
            start.countDown()
            edit.get(15, TimeUnit.SECONDS)
            pause.get(15, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        val saved = room.source(id)
        assertFalse(saved.getBoolean("enabled"))
        assertEquals("新题", saved.getString("title"))
        assertEquals("行星", saved.getString("address"))
        assertEquals(6, saved.getInt("hours"))
        if (archived) assertEquals(3, room.versions(id, "source").getInt("history_total"))
    }

    @Test fun migratedPauseSurvivesEditingAndDisablingInternalState() {
        val role = UUID.randomUUID().toString()
        val room = ReadingRoom(context, role)
        archive(role, false)
        val id = room.saveSource(null, "旧题", "topic", "月球", 4, false).getString("id")
        archive(role, true)
        assertFalse(room.editSource(id, "新题", "topic", "月面", 9).getBoolean("enabled"))
        archive(role, false)
        val reopened = ReadingRoom(context, role)
        assertTrue(reopened.usesArchive)
        assertFalse(reopened.source(id).getBoolean("enabled"))
        assertEquals("新题", reopened.setSourceEnabled(id, true).getString("title"))
        assertEquals(3, reopened.versions(id, "source").getInt("history_total"))
    }
}
