package com.ai.assistance.operit.core.companion

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.*

class StudyStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private fun context(): Context {
        val context = mock<Context>(); val prefs = mock<SharedPreferences>(); val editor = mock<SharedPreferences.Editor>()
        whenever(context.applicationContext).thenReturn(context); whenever(context.filesDir).thenReturn(folder.root)
        // A chapter read checks the mailbox. Keep its local receipts separate from book files.
        whenever(context.noBackupFilesDir).thenReturn(folder.newFolder())
        whenever(context.getSharedPreferences("companion_options", Context.MODE_PRIVATE)).thenReturn(prefs)
        whenever(context.getSharedPreferences("study_runtime", Context.MODE_PRIVATE)).thenReturn(prefs)
        whenever(prefs.all).thenReturn(emptyMap<String, Any>()); whenever(prefs.edit()).thenReturn(editor); whenever(editor.putBoolean(any(), any())).thenReturn(editor)
        val values = mutableMapOf<String, Boolean>()
        whenever(prefs.getBoolean(any(), any())).thenAnswer { values[it.getArgument(0)] ?: it.getArgument(1) }
        whenever(editor.putBoolean(any(), any())).thenAnswer { values[it.getArgument(0)] = it.getArgument(1); editor }
        whenever(editor.commit()).thenReturn(true)
        return context
    }
    private fun store() = StudyStore(context(), "assistant")
    @Test fun writingNotesPersistOutsideTheBookAndItsSyncManifest() {
        val context = context()
        val store = StudyStore(context, "assistant")
        val book = store.create("新书", "writing", "daily", "assistant").getString("id")
        val chapter = store.write(book, null, null, "开篇", "正文", JSONArray(), "assistant", false)
            .getJSONArray("chapters").getJSONObject(0)
        val version = chapter.getString("version")
        val entry = JSONObject().put("operation_id", "op").put("chapter", chapter.getString("id"))
            .put("version", version).put("next", "未公开的结局")
        val sync = com.ai.assistance.operit.data.sync.StudySource(context, "assistant")
        fun published() = sync.keys().associateWith { sync.read(it).toString() }
        val before = published()
        repeat(2) { StudyTool.execute(context, "assistant", "author_note", book, entry, 0) }
        val stored = StudyTool.execute(context, "assistant", "author_notes", book, JSONObject(), 0)
        assertEquals(1, stored.getInt("total"))
        assertEquals("未公开的结局", stored.getJSONArray("items").getJSONObject(0).getString("next"))
        assertEquals(before, published())
        assertFalse(store.recentActivity().toString().contains("未公开的结局"))
        assertFalse(store.readForAI(book, version, 0).toString().contains("未公开的结局"))
        assertThrows(IllegalStateException::class.java) {
            StudyTool.execute(context, "another", "author_notes", book, JSONObject(), 0)
        }
    }
    @Test fun editsKeepOldTextAndItsAnchoredNotesAndRejectConcurrentOverwrite() {
        val store = store(); val id = store.create("故事", "writing", "daily", "user").getString("id")
        val first = store.write(id, null, null, "第一章", "原文", JSONArray(), "user", false).getJSONArray("chapters").getJSONObject(0)
        store.annotate(id, first.getString("version"), 0, 2, "原文", "有趣", "hand", "#123456", JSONArray(), JSONArray(), "user", "note1")
        store.write(id, first.getString("id"), first.getString("version"), "第一章", "改稿", JSONArray(), "user", true)
        assertEquals("原文", store.chapter(id, first.getString("version")).getString("text"))
        assertEquals(first.getString("version"), store.book(id).getJSONArray("notes").getJSONObject(0).getString("version"))
        assertThrows(IllegalStateException::class.java) {
            store.write(id, first.getString("id"), first.getString("version"), "覆盖", "迟到的改稿", JSONArray(), "user", true)
        }
    }
    @Test fun duplicateAnnotationsDoNotDuplicateWakeAndNewEventsSurviveOldAcknowledgement() {
        val store = store(); val id = store.create("故事", "writing", "sex", "user").getString("id")
        repeat(2) { store.annotate(id, null, 0, 0, "", "读后感", "serif", "#123456", JSONArray(), JSONArray(), "user", "same") }
        assertEquals(1, store.book(id).getJSONArray("notes").length())
        val events = store.book(id).getJSONArray("events")
        assertEquals(1, events.length())
        store.userEvent(id, "继续读")
        store.finish(id, setOf(events.getJSONObject(0).getString("id")), "handled")
        val after = store.book(id).getJSONArray("events")
        assertEquals("deferred", after.getJSONObject(0).getString("state")) // A finished model turn did not actually answer the annotation.
        assertEquals("pending", after.getJSONObject(1).getString("state"))
    }
    @Test fun draftsDoNotWakeAndReadingReturnsOnlyRequestedPage() {
        val store = store(); val id = store.create("长篇", "writing", "daily", "user").getString("id")
        val chapter = store.write(id, null, null, "第一章", "文".repeat(14000), JSONArray(), "user", false).getJSONArray("chapters").getJSONObject(0)
        assertEquals(0, store.book(id).getJSONArray("events").length())
        val read = store.readForAI(id, chapter.getString("version"), 6000)
        assertEquals(6000, read.getString("text").length)
        assertEquals(12000, read.getInt("next_offset"))
        assertEquals(14000, read.getInt("total_chars"))
        assertThrows(IllegalStateException::class.java) { store.chapter(id, "foreign-version") }
    }
    @Test fun repliesRetainOldRevisionAnchorAndCannotMoveToAnotherPassage() {
        val store = store(); val id = store.create("故事", "writing", "daily", "user").getString("id")
        val first = store.write(id, null, null, "章节", "原文续文", JSONArray(), "user", false).getJSONArray("chapters").getJSONObject(0)
        val version = first.getString("version")
        store.annotate(id, version, 0, 2, "原文", "喜欢这里", "hand", "#123456", JSONArray(), JSONArray(), "user", "note")
        val parent = store.book(id).getJSONArray("notes").getJSONObject(0).getString("id")
        store.write(id, first.getString("id"), version, "章节", "新稿", JSONArray(), "user", false)
        store.annotate(id, version, 0, 2, "原文", "回复", "hand", "#123456", JSONArray(), JSONArray(), "user", "reply", parent)
        val reply = store.book(id).getJSONArray("notes").getJSONObject(1)
        assertEquals(parent, reply.getString("reply_to"))
        assertEquals(version, reply.getString("version"))
        assertThrows(IllegalStateException::class.java) {
            store.annotate(id, version, 2, 4, "续文", "错位回复", "hand", "#123456", JSONArray(), JSONArray(), "user", "bad-reply", parent)
        }
    }

    @Test fun heldAnnotationsSurviveReopenAndOnlyUserReminderOrEnableReleasesThem() {
        val context = context()
        val store = StudyStore(context, "assistant")
        val id = store.create("书", "writing", "daily", "user").getString("id")
        store.setAutoAnnotationReplies(false)
        store.annotate(id, null, 0, 0, "", "第一条", "hand", "#123456", JSONArray(), JSONArray(), "user", "one")
        val restored = StudyStore(context, "assistant")
        assertFalse(restored.autoAnnotationReplies())
        val first = restored.book(id).getJSONArray("events").getJSONObject(0).getString("id")
        assertFalse(restored.claim(id, setOf(first)))
        restored.remindAnnotations(id)
        assertTrue(restored.claim(id, setOf(first)))
        restored.annotate(id, null, 0, 0, "", "第二条", "hand", "#123456", JSONArray(), JSONArray(), "user", "two")
        val second = restored.book(id).getJSONArray("events").getJSONObject(1).getString("id")
        assertFalse(restored.claim(id, setOf(second)))
        restored.setAutoAnnotationReplies(true)
        assertTrue(restored.claim(id, setOf(second)))
        assertFalse(restored.claim(id, setOf(second)))
        assertTrue(StudyStore(context, "other-assistant").autoAnnotationReplies())
        assertTrue(StudyStore(context, "other-assistant").books().isEmpty())
    }

    @Test fun closingSwitchWithdrawsUnclaimedAutomaticEventsButKeepsExplicitReminder() {
        val store = store()
        val id = store.create("书", "writing", "daily", "user").getString("id")
        store.annotate(id, null, 0, 0, "", "批注", "hand", "#123456", JSONArray(), JSONArray(), "user", "one")
        val event = store.book(id).getJSONArray("events").getJSONObject(0).getString("id")
        store.setAutoAnnotationReplies(false)
        assertFalse(store.claim(id, setOf(event)))
        store.remindAnnotations(id)
        store.setAutoAnnotationReplies(false)
        assertTrue(store.claim(id, setOf(event)))
    }

    @Test fun viewedChaptersAccumulateWithoutClaimingReadCompletionOrSendingWake() {
        val store = store()
        val id = store.create("书", "writing", "daily", "user").getString("id")
        repeat(2) { store.write(id, null, null, "章$it", "正文", JSONArray(), "user", false) }
        val versions = StudyAnnotations.rows(store.book(id).getJSONArray("chapters")).map { it.getString("version") }
        versions.forEach { store.viewedChapter(id, it) }
        store.viewedChapter(id, versions.first())
        val book = store.book(id)
        assertTrue(versions.all { StudyAnnotations.viewed(book, it) })
        assertEquals(2, book.getJSONArray("user_viewed_versions").length())
        assertEquals(0, book.getJSONArray("events").length())
        assertFalse(book.has("user_read"))
    }
}
