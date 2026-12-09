package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class StudyAnnotationDeliveryTest {
    private lateinit var context: Context
    private lateinit var store: StudyStore
    private lateinit var book: String
    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        store = StudyStore(context, "annotation-test")
        book = store.create("书", "writing", "daily", "user").getString("id")
    }
    private fun note(author: String, operation: String, parent: String? = null) = store.annotate(book, null, 0, 0, "", operation,
        "serif", "#123456", JSONArray(), JSONArray(), author, operation, parent)

    @Test fun heldNoteCannotBeAnsweredUntilReleasedAndHandledRequiresAnActualReply() {
        store.setAutoAnnotationReplies(false)
        val first = note("user", "问题一").getJSONArray("notes").getJSONObject(0).getString("id")
        val event = store.book(book).getJSONArray("events").getJSONObject(0).getString("id")
        assertThrows(IllegalStateException::class.java) { note("assistant", "过早回复", first) }
        store.setAutoAnnotationReplies(true)
        assertTrue(store.claim(book, setOf(event)))
        store.finish(book, setOf(event), "handled")
        assertEquals("deferred", store.book(book).getJSONArray("events").getJSONObject(0).getString("state"))
        store.setAutoAnnotationReplies(false); store.setAutoAnnotationReplies(true)
        assertTrue(store.claim(book, setOf(event)))
        note("assistant", "回答", first)
        note("assistant", "回答", first) // Retried successful write has the same operation ID.
        store.finish(book, setOf(event), "handled")
        assertEquals(2, store.book(book).getJSONArray("notes").length())
        assertEquals("handled", store.book(book).getJSONArray("events").getJSONObject(0).getString("state"))
    }

    @Test fun ReadingOneReplyLeavesTheOtherUnreadAcrossReopenAndLegacyMigration() {
        note("assistant", "第一条")
        note("assistant", "第二条")
        val before = store.book(book)
        val first = before.getJSONArray("notes").getJSONObject(0).getString("id")
        val second = before.getJSONArray("notes").getJSONObject(1).getString("id")
        // Pre-upgrade books only had a book-wide count. Reading one must not clear the rest.
        CompanionStore(context).update("study-book:annotation-test:$book") { data ->
            StudyAnnotations.rows(data.getJSONArray("notes")).forEach { it.remove("user_seen") }
        }
        store.acknowledgeNotes(book, setOf(first))
        val reopened = StudyStore(context, "annotation-test").book(book)
        assertFalse(StudyAnnotations.unread(reopened, reopened.getJSONArray("notes").getJSONObject(0)))
        assertTrue(StudyAnnotations.unread(reopened, reopened.getJSONArray("notes").getJSONObject(1)))
        assertEquals(1, reopened.getInt("unread"))
        store.acknowledgeNotes(book, setOf(first))
        assertEquals(1, store.book(book).getInt("unread"))
        store.acknowledgeNotes(book, setOf(second))
        assertEquals(0, store.book(book).getInt("unread"))
    }
}
