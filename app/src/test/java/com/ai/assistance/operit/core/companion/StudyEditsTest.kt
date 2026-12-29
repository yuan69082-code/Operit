package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudyEditsTest {
    @get:Rule val folder = TemporaryFolder()
    private val book = JSONObject("""{
        "id":"b","author":"role","title":"合成作品","section":"writing","category":"daily","source":"",
        "chapters":[{"id":"c","title":"6月23号","version":"v2","author":"role","history":["v1"],"published":true}],
        "events":[{"id":"e","note":"n","state":"pending"}],"notes":[
            {"id":"n","text":"11月2号","author":"role","version":"v1","operation":"add","quote":"旧稿"}]
    }""")
    private val bodies = mutableMapOf(
        "v1" to JSONObject("""{"id":"c","version":"v1","author":"user","text":"旧稿","title":"第一篇","published":true}"""),
        "v2" to JSONObject("""{"id":"c","version":"v2","author":"role","text":"三月份自由","title":"6月23号","published":true}""")
    )
    private fun edits() = StudyEdits("role", book, { bodies.getValue(it) }, { bodies[it.getString("version")] = it })
    private fun head() = book.getJSONArray("chapters").getJSONObject(0)
    private fun current() = bodies.getValue(head().getString("version"))

    @Test fun sameDeviceRestoreAndPairedReplaysKeepReceiptWithoutPrivateText() {
        val removed = edits().remove("user", "note", "n", StudyRemoval.revision(book))
        StudyReceipts(folder.root, "role").remember(removed)
        val reopened = StudyReceipts(folder.root, "role")
        val replay = reopened.project(JSONObject(book.toString()))
        assertTrue(StudyRemoval.noteRemoved(replay, "n"))
        assertTrue(StudyRemoval.operationRemoved(replay, "role", "add"))
        assertEquals(0, replay.getJSONArray("events").length())
        assertEquals(0, StudyRemoval.mergeBook("role", book, replay).getJSONArray("notes").length())
        assertEquals(1, StudyReceipts(folder.root, "other").project(book).getJSONArray("notes").length())
        val stored = folder.root.walk().single { it.isFile }.readText()
        assertFalse(stored.contains("11月2号") || stored.contains("旧稿"))
    }

    @Test fun replayWithAnotherUuidCannotRequeueTheSameRemovedOperation() {
        val removed = edits().remove("user", "note", "n", StudyRemoval.revision(book))
        val stale = JSONObject(book.toString())
        stale.getJSONArray("notes").getJSONObject(0).put("id", "n2")
        stale.getJSONArray("events").getJSONObject(0).put("id", "e2").put("note", "n2")
        val result = StudyRemoval.mergeBook("role", stale, removed)
        assertTrue(StudyRemoval.noteRemoved(result, "n2"))
        assertEquals(0, result.getJSONArray("events").length())
        assertEquals(0, result.getJSONArray("notes").length())
    }

    @Test fun originalAuthorProtectedEvenWhenHeadAuthorIsActor() {
        val revision = StudyRemoval.revision(book)
        assertThrows(IllegalArgumentException::class.java) { edits().remove("role", "chapter", "c", revision) }
        assertThrows(IllegalArgumentException::class.java) { edits().restore("role", "c", "v1", revision) }
        val restored = edits().restore("user", "c", "v1", revision)
        assertEquals(restored, head().getString("version"))
        assertEquals("旧稿", current().getString("text"))
        assertFalse(current().getBoolean("published"))
        assertEquals("三月份自由", bodies.getValue("v2").getString("text"))
        assertThrows(IllegalStateException::class.java) { edits().restore("user", "c", "v1", revision) }
    }

    @Test fun titleBodyAndNoteApplyIndependentlyAndRetryAfterRestart() {
        val preview = edits().fields().associateBy { it.name }
        val title = preview.getValue("chapter:c:title")
        val body = preview.getValue("chapter:c:text")
        assertEquals(CalendarYears.Source.FICTION, body.context.source)
        assertEquals(1, CalendarYears.preview(body.original.text, body.context).pending.size)
        assertNotNull(edits().revise(title.name, title.original, "2026年6月23号", "t"))
        val version = requireNotNull(edits().revise(body.name, body.original, "2027年3月份自由", "b"))
        assertEquals("2026年6月23号", current().getString("title"))
        assertEquals("2027年3月份自由", current().getString("text"))
        assertEquals("三月份自由", bodies.getValue("v2").getString("text"))
        assertEquals(version, edits().revise(body.name, body.original, "2027年3月份自由", "b"))
        assertEquals(4, bodies.size)
        val note = preview.getValue("note:n")
        assertNotNull(edits().revise(note.name, note.original, "2026年11月2号", "n"))
        assertEquals("旧稿", book.getJSONArray("notes").getJSONObject(0).getString("quote"))
        assertNotNull(edits().revise(body.name, Snapshot(version, "2027年3月份自由"), body.original.text, "undo"))
        assertEquals("三月份自由", current().getString("text"))
        assertNull(edits().revise(body.name, body.original, "2026年3月份自由", "stale"))
    }

    @Test fun importsCannotRewriteExternalBodyOrResolveAnotherChapter() {
        book.put("section", "reading").put("author", "source")
        assertEquals(listOf("note:n"), edits().fields().map { it.name })
        assertNull(edits().revise("chapter:c:text", Snapshot("v2","三月份自由"), "新稿", "m"))
        assertThrows(IllegalArgumentException::class.java) { edits().restore("user", "c", "v1", StudyRemoval.revision(book)) }
        assertEquals(2, bodies.size)
    }
}
