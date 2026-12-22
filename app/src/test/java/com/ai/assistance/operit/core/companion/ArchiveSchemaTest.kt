package com.ai.assistance.operit.core.companion

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(OperitStorageTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class ArchiveSchemaTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun memoryDependenciesArePagedLocatorsAndDoNotCrossOwners() {
        val file=File(temporary.newFolder(),"dependencies.sqlite")
        InternalStateArchive(file,"owner").use { archive ->
            repeat(10) { n -> archive.activityWrite("private_time_essence","e$n","private") {
                JSONObject().put("id","e$n").put("parent","private").put("source","memory-uuid").put("draft","long body ".repeat(4000))
            } }
        }
        InternalStateArchive(file,"owner").use { archive ->
            val first=archive.memoryDependencyPage("memory-uuid",0)
            assertEquals(9,first.size)
            assertEquals(2,archive.memoryDependencyPage("memory-uuid",8).size)
            assertTrue(first.all { it.keys().asSequence().toSet()==setOf("kind","id") })
            assertEquals("essence",first.first().getString("kind"))
        }
        InternalStateArchive(file,"other").use { assertTrue(it.memoryDependencyPage("memory-uuid",0).isEmpty()) }
    }

    @Test fun legacySchemaIsInitializedOnceAndExistingPagesRemainReadable() {
        verifyUpgrade(0)
    }

    @Test fun versionTwoAddsSealedSlotsWithoutChangingExistingPages() {
        verifyUpgrade(2)
    }

    private fun verifyUpgrade(fromVersion: Int) {
        val file = File(temporary.newFolder(), "history.sqlite")
        InternalStateArchive(file, "owner").use { archive ->
            archive.activityWrite("waking_note", "note", "private") { JSONObject().put("id", "note")
                .put("parent", "private").put("storage_kind", "waking_note").put("text", "醒后的随记") }
        }
        SQLiteDatabase.openDatabase(file.path, null, 0).use { db ->
            db.execSQL("DROP TABLE calendar_secrets")
            if (fromVersion == 0) db.execSQL("DROP INDEX category_recent")
            db.version = fromVersion
        }
        repeat(3) {
            InternalStateArchive(file, "owner").use { archive ->
                assertEquals("醒后的随记", archive.categoryPage("waking_note", 0, 9, "private").single().getString("text"))
            }
        }
        SQLiteDatabase.openDatabase(file.path, null, 0).use { db ->
            assertEquals(3, db.version)
            db.rawQuery("SELECT scope,id,author,starts_at,body FROM calendar_secrets", null).use {
                assertEquals(0, it.count)
            }
            db.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='index' AND name='category_recent'", null).use {
                assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
            }
        }
        InternalStateArchive(file, "other").use { assertTrue(it.categoryPage("waking_note", 0, 9, "private").isEmpty()) }
    }
}
