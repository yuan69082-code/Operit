package com.ai.assistance.operit.core.companion

import android.app.Application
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
class StudyRecoveryTest {
    private lateinit var store: StudyStore
    private lateinit var book: String

    @Before fun setup() {
        store = StudyStore(RuntimeEnvironment.getApplication(), "study-recovery")
        book = store.create("测试书", "writing", "daily", "user").getString("id")
    }

    private fun events() = store.book(book).getJSONArray("events").objects()
    private fun prompt(snapshot: JSONObject, ids: Set<String>): List<JSONObject> {
        val text = StudyStore.Work(store, snapshot, "chat", ids).prompt()
        return JSONObject(text.substringAfter('\n')).getJSONArray("events").objects()
    }

    @Test fun scheduledReadingDoesNotInventNewUserWriting() {
        store.schedule(book, 5, "读第二章")
        val row = events().single()
        val work = StudyStore.Work(store, store.book(book), "chat", setOf(row.getString("id")))
        assertFalse(work.prompt().contains("用户在共读/写作里有新的内容"))
        assertTrue(work.prompt().contains("先前预约"))
        assertTrue(work.prompt().contains("读第二章"))
    }

    @Test fun repeatedRecoveryKeepsPublishedVersionDespiteLaterDraft() {
        val first = store.write(book, null, null, "开篇", "初稿", JSONArray(), "user", true)
            .getJSONArray("chapters").getJSONObject(0)
        val original = events().single()
        val version = first.getString("version")
        store.write(book, first.getString("id"), version, "开篇", "新稿", JSONArray(), "user", false)
        var id = original.getString("id")
        for (state in listOf("unknown", "failed")) {
            assertTrue(store.claim(book, setOf(id)))
            store.finish(book, setOf(id), state, "中断")
            repeat(2) { store.retry(book) }
            val next = events().single { it.getString("state") == "pending" }
            assertEquals(id, next.getString("recovery_of"))
            id = next.getString("id")
        }
        val snapshot = store.book(book)
        val reminder = prompt(snapshot, setOf(id)).single()
        val target = reminder.getJSONObject("original_event")
        assertEquals(original.getString("id"), target.getString("id"))
        assertEquals(original.getString("action"), target.getString("action"))
        assertEquals(version, target.getString("chapter"))
        assertEquals("初稿", store.chapter(book, target.getString("chapter")).getString("text"))
        assertFalse(snapshot.toString().contains("original_event"))
        assertTrue(store.claim(book, setOf(id)))
        store.finish(book, setOf(id), "handled")
        store.retry(book)
        assertTrue(events().none { it.getString("state") == "pending" })
    }

    @Test fun olderRemindersPreserveEachAppointmentWithoutExposingUnselectedEvents() {
        store.schedule(book, 1, "读第二节")
        store.schedule(book, 2, "核对结尾")
        val snapshot = store.book(book)
        val rows = snapshot.getJSONArray("events")
        val originals = rows.objects()
        val ids = originals.mapIndexed { index, source ->
            val id = "recovery:$index"
            rows.put(StudyPolicy.event("用户重新提醒", null, null)
                .put("id", id).put("recovery_of", source.getString("id")))
            id
        }.toSet()
        rows.put(StudyPolicy.event("不相关的预约", null, null))
        val restored = prompt(snapshot, ids)
        assertEquals(2, restored.size)
        for ((index, event) in restored.withIndex()) {
            val target = event.getJSONObject("original_event")
            assertEquals(originals[index].getString("action"), target.getString("action"))
            assertEquals(originals[index].getLong("at"), target.getLong("at"))
            assertFalse(target.has("chapter"))
        }
        assertFalse(restored.toString().contains("不相关的预约"))
    }

    @Test fun brokenLinksCannotResolveToAnotherEventOrObstructNormalDelivery() {
        fun recovery(id: String, prior: String) = StudyPolicy.event("用户重新提醒", null, null)
            .put("id", id).put("recovery_of", prior)
        val normal = StudyPolicy.event("用户读完本章", "v", null).put("id", "normal")
        CompanionStore(RuntimeEnvironment.getApplication()).update("study-book:${store.role}:$book") { data ->
            data.getJSONArray("events").put(recovery("x", "y")).put(recovery("y", "x"))
                .put(recovery("z", "missing")).put(normal)
        }
        assertFalse(store.claim(book, setOf("x", "y", "z", "normal")))
        val rows = events()
        assertTrue(rows.take(3).all { it.getString("state") == "failed" && it.optString("error").isNotBlank() })
        assertEquals("pending", rows.last().getString("state"))
        assertTrue(store.claim(book, setOf("normal")))
        val event = prompt(store.book(book), setOf("normal")).single()
        assertEquals("v", event.getString("chapter"))
        assertFalse(event.has("original_event"))
    }

    @Test fun laterReplySuppressesPendingAnnotationRecovery() {
        fun note(author: String, parent: String?) = store.annotate(book, null, 0, 0, "", "留言",
            "serif", "#123456", JSONArray(), JSONArray(), author, author, parent)
        val noteId = note("user", null).getJSONArray("notes").getJSONObject(0).getString("id")
        val original = setOf(events().single().getString("id"))
        assertTrue(store.claim(book, original))
        store.finish(book, original, "unknown")
        store.retry(book)
        val pending = events().single { it.has("recovery_of") }
        val ids = setOf(pending.getString("id"))
        assertEquals("study-reply:$noteId", prompt(store.book(book), ids).single().getString("operation_id"))
        note(store.role, noteId)
        assertFalse(store.claim(book, ids))
        store.retry(book)
        assertTrue(StudyAnnotations.reminders(store.book(book)).isEmpty())
    }
}
