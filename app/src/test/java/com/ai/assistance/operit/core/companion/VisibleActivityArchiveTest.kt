package com.ai.assistance.operit.core.companion

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.ai.assistance.operit.ui.features.settings.screens.readAutonomyRecordBatch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class VisibleActivityArchiveTest {
    @Test fun replacingTheOnlyMatchAfterReading32KeysDoesNotMakeTheDayEmpty() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val archive = VisibleActivityArchive(context)
        val role = "date-scan-test"
        for (n in 0..32) store.activityWrite(role, "activity", "R$n", "private") {
            JSONObject().put("id", "R$n").put("owner", role).put("parent", "private")
                .put("storage_kind", "activity").put("version", 1).put("at", if (n == 0) 1500L else 3000L)
        }
        val browse = archive.open(role, VisibleActivitySource.NOTES)
        val first = readAutonomyRecordBatch(1000L, 2000L, 0) { archive.page(browse, it) }
        assertTrue(first.items.isEmpty())
        assertEquals(32, first.nextOffset)

        val replacement = checkNotNull(store.activityRead(role, "activity", "R0")).put("version", 2)
        val file = File(context.filesDir, "companion/internal-state-history.sqlite")
        SQLiteDatabase.openDatabase(file.path, null, 0).use { db ->
            db.execSQL("INSERT OR REPLACE INTO category_current(scope,kind,id,parent,payload) VALUES(?,?,?,?,?)",
                arrayOf(SubjectStateBoundary.scope(role, "internal-state"), "activity", "R0", "private", replacement.toString()))
        }

        val older = readAutonomyRecordBatch(1000L, 2000L, checkNotNull(first.nextOffset)) { archive.page(browse, it) }
        assertNull(older.nextOffset)
        assertEquals("R0", older.items.single().getString("id"))
        assertEquals(2, older.items.single().getInt("version"))
        assertEquals(1500L, older.items.single().getLong("at"))
    }
}
