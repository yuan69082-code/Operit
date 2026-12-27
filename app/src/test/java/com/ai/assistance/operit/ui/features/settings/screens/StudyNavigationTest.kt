package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyNavigationTest {
    @Test
    fun roomShortcutsOpenTheMatchingSection() {
        assertEquals("书房", initialRoomTab("日记"))
        assertEquals("日记", initialStudySection("日记"))
        assertEquals("资料", initialStudySection("资料库"))
        assertEquals("书架", initialStudySection("阅读角"))
        assertTrue(returnToRoom("房间", "书房"))
        assertTrue(returnToRoom("房间", "布置"))
        assertFalse(returnToRoom("布置", "布置"))
        assertFalse(returnToRoom(initialRoomTab("资料库"), "书房"))
    }

    @Test
    fun aChapterReturnsToTheSectionThatOpenedIt() {
        assertEquals("notes", studyBookBackTarget("chapter", "notes"))
        assertEquals("contents", studyBookBackTarget("chapter", "contents"))
        assertEquals("contents", studyBookBackTarget("notes", "notes"))
        assertNull(studyBookBackTarget("contents", "notes"))
    }

    @Test
    fun longTextFoldsByLinesAsWellAsLength() {
        assertTrue(readingTextNeedsFold("字\n".repeat(400)))
        assertTrue(readingTextNeedsFold("长".repeat(1_999)))
        assertFalse(readingTextNeedsFold("短段落\n".repeat(3)))
    }

    @Test
    fun newWritingChapterWithoutNotesOffersItsExactVersion() {
        val book = writingBook(listOf(chapter("next", "v2")), emptyList()).put("unread", 1)
        val updates = studyUnread(book)
        assertEquals(listOf(UnseenStudyChapter("next", "v2")), updates.chapterVersions)
        assertTrue(updates.noteIds.isEmpty())

        book.put("user_viewed_versions", JSONArray(listOf("v1")))
        assertEquals(updates, studyUnread(book))
        book.put("user_viewed_versions", JSONArray(listOf("v1", "v2")))
        assertEquals(StudyUnread(emptyList(), emptySet()), studyUnread(book))
    }

    @Test
    fun absentBodyAndWrongVersionCannotBecomeAViewedChapter() {
        val book = writingBook(listOf(chapter("next", "v2")), emptyList()).put("unread", 1)
        val requested = studyUnread(book).chapterVersions.single()
        val missing = assertThrows(IllegalStateException::class.java) {
            readStudyChapterVersion(requested.version) { version ->
                assertEquals("v2", version)
                JSONObject().put("version", version)
            }
        }
        assertEquals("章节正文不存在", missing.message)
        assertThrows(IllegalStateException::class.java) {
            readStudyChapterVersion(requested.version) { JSONObject().put("version", "v3").put("text", "另一版") }
        }
        assertEquals(listOf(requested), studyUnread(book).chapterVersions)
        assertTrue(studyUnread(book).noteIds.isEmpty())

        val photoOnly = JSONObject().put("version", "v2").put("text", "").put("photos", JSONArray(listOf("fixture.png")))
        assertEquals(photoOnly, readStudyChapterVersion(requested.version) { photoOnly })
    }

    @Test
    fun markingChapterViewedKeepsUnseenNotesAndBatchNamesOnlyDisplayedIds() {
        val own = JSONObject().put("id", "own").put("author", "user").put("user_seen", false)
        val prior = JSONObject().put("id", "seen").put("author", "assistant").put("user_seen", true)
        val book = writingBook(listOf(chapter("next", "v2")), listOf(own, prior, note("unseen"))).put("unread", 2)
        book.put("user_viewed_versions", JSONArray(listOf("v2")))
        val displayed = studyUnread(book)
        assertTrue(displayed.chapterVersions.isEmpty())
        assertEquals(setOf("unseen"), displayed.noteIds)

        book.getJSONArray("notes").put(note("arrivedLater"))
        assertEquals(setOf("unseen"), displayed.noteIds)
        assertEquals(setOf("unseen", "arrivedLater"), studyUnread(book).noteIds)
    }

    @Test
    fun importedOwnAndDraftChaptersDoNotCreateAnUnreadChapterAction() {
        val book = writingBook(
            listOf(
                chapter("import", "v1", author = "source"),
                chapter("own", "v2", author = "user"),
                chapter("draft", "v3", published = false),
            ),
            listOf(note("unseen")),
        ).put("unread", 0)
        assertEquals(StudyUnread(emptyList(), setOf("unseen")), studyUnread(book))
    }

    private fun writingBook(chapters: List<JSONObject>, notes: List<JSONObject>) = JSONObject()
        .put("section", "writing").put("category", "daily")
        .put("chapters", JSONArray(chapters)).put("notes", JSONArray(notes))

    private fun chapter(id: String, version: String, author: String = "assistant", published: Boolean = true) =
        JSONObject().put("id", id).put("version", version).put("author", author).put("published", published)

    private fun note(id: String) = JSONObject().put("id", id).put("author", "assistant").put("user_seen", false)
}
