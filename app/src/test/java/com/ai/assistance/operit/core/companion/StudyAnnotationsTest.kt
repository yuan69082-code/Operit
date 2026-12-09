package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StudyAnnotationsTest {
    private fun note(id: String, parent: String? = null, at: Long = 1) = JSONObject()
        .put("id", id).put("reply_to", parent).put("at", at).put("author", "assistant")

    @Test fun interleavedRepliesStayWithTheirOriginalParagraphThreadAndTarget() {
        val notes = listOf(note("a"), note("b", at = 2), note("a1", "a", 3), note("b1", "b", 4), note("a2", "a1", 5))
        val threads = StudyAnnotations.threads(notes)
        assertEquals(listOf("a", "a1", "a2"), threads[0].notes.map { it.getString("id") })
        assertEquals(listOf("b", "b1"), threads[1].notes.map { it.getString("id") })
        assertEquals("a1", threads[0].replies.last().getString("reply_to"))
    }

    @Test fun automaticAnnotationsAreIndividualWhileAnExplicitBatchWorksWithSwitchOff() {
        fun event(id: String, delivery: String) = StudyPolicy.event("批注", null, id).put("at", 1).put("delivery", delivery)
        val automatic = listOf(event("a", "individual"), event("b", "individual"))
        assertEquals(1, StudyAnnotations.next(automatic, true, 2).size)
        assertTrue(StudyAnnotations.next(automatic, false, 2).isEmpty())
        val batch = listOf(event("a", "batch"), event("b", "batch"))
        assertEquals(2, StudyAnnotations.next(batch, false, 2).size)
        batch[0].put("state", "processing")
        assertEquals("b", StudyAnnotations.next(batch, false, 2).single().getString("note"))
    }

    @Test fun individualReadMarkersAreNotErasedByReadingOtherNotesOrOlderBookFlags() {
        val book = JSONObject().put("unread", 0)
        assertTrue(StudyAnnotations.unread(book, note("new").put("user_seen", false)))
        assertFalse(StudyAnnotations.unread(book, note("seen").put("user_seen", true)))
        assertFalse(StudyAnnotations.unread(book, note("own").put("author", "user")))
        assertFalse(StudyAnnotations.unread(book, note("legacy")))
        book.put("unread", 2)
        assertTrue(StudyAnnotations.unread(book, note("legacy")))
        assertFalse(StudyAnnotations.unread(book, note("seen").put("user_seen", true)))
    }
}
