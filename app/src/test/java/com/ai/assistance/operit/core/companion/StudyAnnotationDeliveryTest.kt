package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.tools.ToolInputs
import org.json.JSONArray
import org.json.JSONObject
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

    private fun events() = StudyAnnotations.rows(store.book(book).getJSONArray("events"))
    private fun next() = StudyAnnotations.next(events(), store.autoAnnotationReplies(), System.currentTimeMillis())

    @Test fun manualReminderDrains47NotesInBoundedGroupsAndDoesNotClaimLaterHeldNotes() {
        store.setAutoAnnotationReplies(false)
        repeat(47) { note("user", "问题$it") }
        val expected = events().map { it.getString("note") }
        store.remindAnnotations(book)
        note("user", "后来留下的批注")
        val delivered = mutableListOf<String>()
        repeat(16) {
            val batch = next()
            assertTrue(batch.size in 1..3)
            val ids = batch.map { it.getString("id") }.toSet()
            val work = StudyStore.Work(store, store.book(book), "chat", ids)
            assertTrue(store.claim(book, ids))
            val targets = JSONObject(work.prompt().substringAfter('\n')).getJSONArray("events")
            for (target in StudyAnnotations.rows(targets)) {
                val id = target.getString("note")
                delivered.add(id)
                note("annotation-test", target.getString("operation_id"), id)
            }
            store.finish(book, ids, "handled")
        }
        assertEquals(expected, delivered)
        assertTrue(next().isEmpty())
        assertEquals("held", StudyAnnotations.reminders(store.book(book)).single().getString("state"))
    }

    @Test fun timeoutAfterOneWritePreservesOnlyUnansweredTargetOnExplicitRecovery() {
        store.setAutoAnnotationReplies(false)
        val version = store.write(book, null, null, "一", "段落", JSONArray(), "user", false)
            .getJSONArray("chapters").getJSONObject(0).getString("version")
        repeat(2) {
            store.annotate(book, version, 0, 2, "段落", "问题$it", "hand", "#123456",
                JSONArray(), JSONArray(), "user", "note-$it")
        }
        store.remindAnnotations(book)
        val batch = next()
        val ids = batch.map { it.getString("id") }.toSet()
        assertTrue(store.claim(book, ids))
        val parent = batch.first().getString("note")
        val args = JSONObject().put("reply_to", parent).put("text", "已回复")
        assertThrows(ToolInputs.Invalid::class.java) { StudyTool.execute(context, store.role, "reply", book, args, 0) }
        assertEquals(2, store.book(book).getJSONArray("notes").length())
        val receipt = StudyTool.execute(context, store.role, "reply", book, args.put("operation_id", "study-reply:$parent"), 0)
        val read = StudyTool.execute(context, store.role, "note", book, JSONObject().put("note_id", parent), 0)
        assertEquals(receipt.getString("reply_id"), read.getJSONArray("assistant_reply_ids").getString(0))
        store.finish(book, ids, "unknown", "超时")
        assertTrue(next().isEmpty())
        assertEquals("handled", events().first().getString("state"))
        assertEquals("unknown", StudyAnnotations.reminders(store.book(book)).single().getString("state"))
        store.remindAnnotations(book)
        store.retry(book)
        val recovery = next().single()
        assertEquals(batch.last().getString("note"), recovery.getString("note"))
        assertEquals(version, recovery.getString("chapter"))
        assertEquals(batch.last().getString("id"), recovery.getString("recovery_of"))
    }

    @Test fun finishedButMissingGetsOneSeparateTurnAndLateReplyPreventsDuplicate() {
        store.setAutoAnnotationReplies(true)
        note("user", "问题")
        val event = next().single()
        val ids = setOf(event.getString("id"))
        val initial = StudyStore.Work(store, store.book(book), "chat", ids)
        assertTrue(store.claim(book, ids))
        store.finish(book, ids, "handled")
        val due = events().single().getLong("retry_at")
        assertTrue(StudyAnnotations.next(events(), true, due - 1).isEmpty())
        assertTrue(StudyAnnotations.next(events(), false, due).isEmpty())
        assertEquals(event.getString("id"), StudyAnnotations.next(events(), true, due).single().getString("id"))
        CompanionStore(context).update("study-book:annotation-test:$book") {
            it.getJSONArray("events").getJSONObject(0).put("retry_at", 1L)
        }
        val followUp = StudyStore.Work(store, store.book(book), "chat", ids)
        assertNotEquals(initial.triggerId, followUp.triggerId)
        assertEquals(initial.prompt(), followUp.prompt())
        assertTrue(store.claim(book, ids))
        store.finish(book, ids, "handled")
        assertTrue(StudyAnnotations.next(events(), true, Long.MAX_VALUE).isEmpty())
        store.remindAnnotations(book)
        note("assistant", "后续聊天已回", event.getString("note"))
        assertFalse(store.claim(book, ids))
        assertTrue(StudyAnnotations.reminders(store.book(book)).isEmpty())
        assertTrue(next().isEmpty())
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
