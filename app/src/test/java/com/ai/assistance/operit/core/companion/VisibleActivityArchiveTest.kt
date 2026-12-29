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
    @Test fun rollingBackTheLaterParagraphKeepsTheEarlierVisibleSummary() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val ref = ActivityNotes.Ref("retained-note-role", "retained-note-chat", "retained-note-activity")
        val store = CompanionStore(context)
        store.activityWrite(ref.role, "activity", ref.id, "private") {
            JSONObject().put("id", ref.id).put("owner", ref.role).put("parent", "private").put("storage_kind", "activity")
        }
        val a = "应继续显示的随记 A"
        val b = "已撤回的随记 B"
        val stream = ActivityNoteStream(
            "retained-summary",
            { key, text, waking -> ActivityNotes.note(context, ref, key, text, waking) },
            { key -> ActivityNotes.withdraw(context, ref, key) },
            { key -> ActivityNotes.part(context, ref, key, "private_choice", JSONObject()) },
        )
        fun head() = checkNotNull(store.activityRead(ref.role, "activity", ref.id))
        stream.savepoint("beginning")
        stream.append("<activity_note>$a</activity_note>")
        stream.savepoint("after-a")
        repeat(21) { index -> ActivityNotes.part(context, ref, "unrelated-$index", "private_choice", JSONObject()) }
        stream.append("<activity_note>$b</activity_note>")
        assertEquals(b, head().getString("note_preview"))

        stream.rollback("after-a")
        assertEquals(a, head().getString("note_preview"))
        assertTrue(head().getBoolean("has_note"))

        stream.rollback("beginning")
        assertTrue(!head().has("note_preview"))
        assertTrue(!head().optBoolean("has_note"))
    }

    @Test fun displayNotePreviewKeepsTheFullCharacterAtItsBoundary() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val ref = ActivityNotes.Ref("preview-role", "preview-chat", "preview-activity")
        val store = CompanionStore(context)
        store.activityWrite(ref.role, "activity", ref.id, "private") {
            JSONObject().put("id", ref.id).put("owner", ref.role).put("parent", "private").put("storage_kind", "activity")
        }
        val preview = "字".repeat(239) + "🌱"
        val fullText = preview + "随记的剩余正文"
        ActivityNotes.note(context, ref, "synthetic-note", fullText, waking = false)

        val archive = VisibleActivityArchive(context)
        val summary = archive.page(archive.open(ref.role, VisibleActivitySource.NOTES), 0)
            .getJSONArray("items").getJSONObject(0)
        val part = archive.page(archive.open(ref.role, VisibleActivitySource.PARTS, ref.id), 0)
            .getJSONArray("items").getJSONObject(0)
        assertEquals(preview, summary.getString("note_preview"))
        assertEquals(fullText, part.getJSONObject("content").getString("text"))
    }

    @Test fun aWithdrawalRemainsAtItsOriginalOffsetInBothReadingViews() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = CompanionStore(context)
        val archive = VisibleActivityArchive(context)
        val role = "notes-withdrawal-test"
        val ref = ActivityNotes.Ref(role, "synthetic-chat", "synthetic-activity")
        fun create(kind: String, id: String, parent: String) =
            JSONObject().put("storage_kind", kind).put("id", id).put("owner", role).put("parent", parent)
        store.activityWrite(role, "activity", ref.id, "private") {
            create("activity", ref.id, "private").put("note_preview", "合成段落")
        }
        repeat(9) { index ->
            val id = "${ref.id}:$index"
            store.activityWrite(role, "activity_part", id, ref.id) {
                create("activity_part", id, ref.id).put("kind", "waking")
            }
            store.activityWrite(role, "waking_note", id, "private") { create("waking_note", id, "private") }
        }
        val parts = archive.open(role, VisibleActivitySource.PARTS, ref.id)
        val waking = archive.open(role, VisibleActivitySource.WAKING_NOTES)
        for (browse in listOf(parts, waking)) assertEquals(8, archive.page(browse, 0).getInt("next_offset"))

        val before = VisibleActivityArchive.changes.value
        ActivityNotes.withdraw(context, ref, "0")
        assertTrue(VisibleActivityArchive.changes.value > before)
        val currentHead = checkNotNull(store.activityRead(role, "activity", ref.id))
        assertTrue(!currentHead.has("note_preview"))
        for (browse in listOf(parts, waking)) {
            val tail = archive.page(browse, 8).getJSONArray("items").getJSONObject(0)
            assertEquals("${ref.id}:0", tail.getString("id"))
            assertTrue(tail.getBoolean("withdrawn"))
        }

        val firstRevision = VisibleActivityArchive.changes.value
        ActivityNotes.withdraw(context, ref, "1")
        assertEquals(currentHead.getInt("version"), store.activityRead(role, "activity", ref.id)?.getInt("version"))
        assertTrue(VisibleActivityArchive.changes.value > firstRevision)
        for (browse in listOf(parts, waking)) {
            val first = archive.page(browse, 0).getJSONArray("items")
            assertEquals("${ref.id}:1", first.getJSONObject(7).getString("id"))
            assertTrue(first.getJSONObject(7).getBoolean("withdrawn"))
        }
    }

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
