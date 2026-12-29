package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyRemovalTest {
    private val role = "card-a"
    private fun book() = JSONObject("""{
        "id":"b","author":"card-a","section":"writing","category":"daily","title":"合成书",
        "chapters":[{"id":"c","version":"v2","history":["v1"],"author":"card-a","published":true}],
        "notes":[{"id":"n","version":"v1","text":"原留言","author":"user","operation":"create","quote":"摘录"},
                 {"id":"r","version":"v1","text":"回信","author":"card-a","operation":"reply","reply_to":"n","quote":"摘录"}],
        "events":[{"id":"e","chapter":"v1","note":"n","state":"pending"},{"id":"retry","recovery_of":"e"},{"id":"safe"}],
        "user_read":"v2","ai_read":{"version":"v1"},"user_viewed_versions":["v2"],"unread":1
    }""")
    private fun remove(row: JSONObject, kind: String, id: String, actor: String = "user") =
        StudyRemoval.removeBook(role, actor, row, StudyRemoval.revision(row), kind, id)

    private fun denied(block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue(error is IllegalArgumentException || error is IllegalStateException)
    }

    @Test fun fingerprintSortsNestedObjectKeysButPreservesArrayOrderAndTypes() {
        val left = JSONObject("""{"Aa":{"BB":1,"Aa":[{"Aa":true,"BB":null},2]},"BB":"x:y"}""")
        val right = JSONObject("""{"BB":"x:y","Aa":{"Aa":[{"BB":null,"Aa":true},2],"BB":1.0}}""")
        assertEquals(StudyRemoval.revision(left), StudyRemoval.revision(right))
        right.getJSONObject("Aa").put("Aa", JSONArray("""[2,{"BB":null,"Aa":true}]"""))
        assertFalse(StudyRemoval.revision(left) == StudyRemoval.revision(right))
        assertFalse(StudyRemoval.revision(JSONObject().put("n", "1")) ==
            StudyRemoval.revision(JSONObject().put("n", 1)))
    }

    @Test fun permissionsAndStalePreview() {
        val original = book()
        denied { remove(original, "note", "n", role) }
        denied { remove(original, "book", "b", role) }
        denied { remove(original, "chapter", "c", "card-b") }
        denied { remove(original, "note", "c") }
        denied { remove(book().put("owner", "card-b"), "book", "b") }
        val token = StudyRemoval.revision(original)
        original.getJSONArray("chapters").getJSONObject(0).put("version", "v3")
        denied { StudyRemoval.removeBook(role, "user", original, token, "chapter", "c") }
        assertEquals(1, remove(original, "note", "r", role).getJSONArray("notes").length())
    }

    @Test fun chapterRemovalRedactsAnchorButKeepsRepliesAndUnrelatedEvents() {
        val original = book()
        val result = remove(original, "chapter", "c")
        assertEquals(0, result.getJSONArray("chapters").length())
        assertEquals(2, result.getJSONArray("notes").length())
        assertTrue(result.getJSONArray("notes").getJSONObject(0).getBoolean("anchor_deleted"))
        assertFalse(result.toString().contains("摘录"))
        assertEquals("safe", result.getJSONArray("events").getJSONObject(0).getString("id"))
        assertEquals(1, result.getJSONArray("events").length())
        assertFalse(result.has("ai_read") || result.has("user_read"))
        assertEquals(0, result.getJSONArray("user_viewed_versions").length())
        assertTrue(original.toString().contains("摘录"))
    }

    @Test fun concurrentRemovalsAndStaleReplay() {
        val original = book()
        val left = remove(original, "note", "n")
        val right = remove(original, "chapter", "c")
        val merged = StudyRemoval.mergeBook(role, original, left, right)
        val reply = merged.getJSONArray("notes").getJSONObject(0)
        assertEquals(1, merged.getJSONArray("notes").length())
        assertTrue(reply.getBoolean("parent_deleted"))
        assertTrue(reply.getBoolean("anchor_deleted"))
        assertTrue(StudyRemoval.operationRemoved(merged, "user", "create"))
        assertFalse(StudyRemoval.operationRemoved(merged, role, "create"))
        assertEquals(0, merged.getJSONArray("chapters").length())
        val replay = StudyRemoval.mergeBook(role, JSONObject(merged.toString()), original)
        assertEquals(StudyRemoval.revision(merged), StudyRemoval.revision(replay))
        denied { StudyRemoval.mergeBook("card-b", original, left) }
        denied { StudyRemoval.mergeBook(role, original, book().put("id", "other")) }
    }

    @Test fun wholeBookAndOfflineRevision() {
        val old = book()
        val gone = remove(old, "book", "b")
        assertTrue(gone.getBoolean("deleted"))
        assertFalse(gone.toString().contains("原留言"))
        assertEquals(StudyRemoval.revision(gone), StudyRemoval.revision(StudyRemoval.mergeBook(role, old, gone)))
        val fresh = book()
        fresh.getJSONArray("chapters").getJSONObject(0).put("version", "v3")
            .put("history", JSONArray(listOf("v1", "v2")))
        val kept = StudyRemoval.mergeBook(role, gone, fresh)
        assertFalse(kept.optBoolean("deleted"))
        assertEquals("v3", kept.getJSONArray("chapters").getJSONObject(0).getString("version"))
        assertEquals(0, kept.getJSONArray("chapters").getJSONObject(0).getJSONArray("history").length())
        assertEquals("writing", kept.getString("section"))
        assertEquals(0, kept.getJSONArray("notes").length())
    }

    @Test fun diaryGrantOwnershipAndFutureEdits() {
        val diary = JSONObject().put("id","d").put("author",role).put("owner",role)
            .put("version",2).put("created",120).put("text","合成日记")
        fun request(actor: String, grant: Boolean) =
            StudyRemoval.removeRecord(role, actor, "diary", diary, StudyRemoval.revision(diary), grant)
        denied { request(role, false) }
        val marker = request(role, true)
        assertFalse(marker.has("text"))
        fun deleted() = StudyRemoval.mergeRecord(role, "diary", diary, marker).optBoolean("deleted")
        assertTrue(deleted())
        diary.put("version", 1)
        assertTrue(deleted())
        diary.put("version", 3)
        assertFalse(deleted())
        diary.put("version", 2).put("text", "同版本另一稿")
        assertFalse(deleted())
        diary.put("edited_by", "user")
        denied { request(role, true) }
        assertTrue(request("user", false).getBoolean("deleted"))
    }

    @Test fun readingEntryNeedsCreatorProofAndRespectsReimport() {
        val row = JSONObject().put("id","url-id").put("owner",role).put("added",20)
            .put("summary","合成材料").put("updated_by",role)
        fun removeEntry() = StudyRemoval.removeRecord(role, role, "entry", row, StudyRemoval.revision(row))
        denied { removeEntry() }
        row.put("added_by",role)
        val marker = removeEntry()
        assertFalse(marker.has("summary"))
        assertTrue(StudyRemoval.mergeRecord(role, "entry", row, marker).getBoolean("deleted"))
        row.put("added",25)
        assertFalse(StudyRemoval.mergeRecord(role, "entry", row, marker).optBoolean("deleted"))
        row.put("user_note","用户批注")
        denied { removeEntry() }
        denied { StudyRemoval.mergeRecord(role, "diary", row, marker) }
    }
}
