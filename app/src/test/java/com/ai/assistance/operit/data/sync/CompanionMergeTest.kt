package com.ai.assistance.operit.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.ai.assistance.operit.core.companion.StudyStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.*

class CompanionMergeTest {
    @get:Rule val folder = TemporaryFolder()
    private fun phone(): Context {
        val context = mock<Context>()
        val prefs = mock<SharedPreferences>()
        val editor = mock<SharedPreferences.Editor>()
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.filesDir).thenReturn(folder.newFolder())
        whenever(context.getSharedPreferences(any(), any())).thenReturn(prefs)
        whenever(prefs.all).thenReturn(emptyMap<String, Any>())
        whenever(prefs.edit()).thenReturn(editor)
        whenever(editor.putBoolean(any(), any())).thenReturn(editor)
        whenever(editor.commit()).thenReturn(true)
        return context
    }

    @Test fun offlineBookRevisionsAndNotesReachAnotherRoleLocallyWithoutCrossingAssistants() = runBlocking {
        val a = phone()
        val b = phone()
        val writer = StudyStore(a, "first")
        val reader = StudyStore(b, "second")
        val source = StudySource(a, "first")
        val destination = StudySource(b, "second")
        val id = writer.create("新书", "writing", "daily", "user").getString("id")
        val chapter = writer.write(id, null, null, "一", "正文", JSONArray(), "user", false)
            .getJSONArray("chapters").getJSONObject(0)
        val old = chapter.getString("version")
        writer.annotate(id, old, 0, 2, "正文", "批注", "hand", "#123456", JSONArray(), JSONArray(), "user", "op")
        writer.write(id, chapter.getString("id"), old, "一", "修改", JSONArray(), "user", false)
        repeat(2) {
            for (key in source.keys()) destination.apply(key, destination.read(key)?.toString(), source.read(key))
        }
        assertEquals(1, reader.books().size)
        assertEquals("正文", reader.chapter(id, old).getString("text"))
        assertEquals(1, reader.book(id).getJSONArray("notes").length())
        assertTrue(StudyStore(b, "unrelated").books().isEmpty())
        val key = "book:$id"
        val before = destination.read(key).toString()
        reader.annotate(id, old, 0, 2, "正文", "回来", "hand", "#123456", JSONArray(), JSONArray(), "user", "peer")
        val changed = runCatching { destination.apply(key, before, source.read(key)) }
        assertTrue(changed.exceptionOrNull() is IllegalStateException)
        source.apply(key, source.read(key)?.toString(), destination.read(key))
        assertEquals(2, writer.book(id).getJSONArray("notes").length())
    }

    @Test fun disjointAnnotationsMergeWithoutResurrectingPrunedEvents() {
        fun note(id: String) = JSONObject().put("id",id)
        val base = JSONObject().put("notes",JSONArray()).put("events",JSONArray().put(note("done")))
        val a = JSONObject(base.toString()).put("notes",JSONArray().put(note("a"))).put("events", JSONArray())
        val b = JSONObject(base.toString()).put("notes",JSONArray().put(note("b")))
        val result = CompanionMerge.merge("book:a",base,a,b)
        assertFalse(result.preserve)
        assertEquals(2,result.value!!.getJSONArray("notes").length())
        assertEquals(0,result.value.getJSONArray("events").length())
    }

    @Test fun anOfflineCommentCannotReplaceTheRunnersProgressOrReopenTheSlot() {
        val slot = JSONObject().put("id", "slot").put("activity", "write").put("start", 1L).put("end", 2L)
            .put("status", "working").put("started", true).put("progress", "first")
        fun plan(item: JSONObject) = JSONObject().put("version", 2).put("items", JSONArray().put(item))
        val base = plan(slot)
        val annotated = plan(JSONObject(slot.toString()).put("annotation_thread", "thread").put("user_comment_count", 1))
        for (status in listOf("working", "completed")) {
            val advanced = plan(JSONObject(slot.toString()).put("status", status).put("progress", "third"))
            for (runner in listOf(true, false)) {
                val result = CompanionMerge.merge("private_time_plan:day", base,
                    if (runner) advanced else annotated, if (runner) annotated else advanced, runner)
                val item = requireNotNull(result.value).getJSONArray("items").getJSONObject(0)
                assertEquals(status, item.getString("status"))
                assertEquals("third", item.getString("progress"))
                assertEquals("thread", item.getString("annotation_thread"))
                assertEquals(1, item.getInt("user_comment_count"))
            }
        }
    }

    @Test fun concurrentPlansRespectTwoPerCellAndConflictingDeletesKeepACopy() {
        fun plan(vararg ids: String) = JSONObject().put("version",2).put("items",JSONArray(ids.map {
            JSONObject().put("id",it).put("activity","write").put("status","planned").put("start",0).put("end",60000)
        }))
        val key = "private_time_plan:day"
        val merged = CompanionMerge.merge(key,plan(),plan("a"),plan("b"))
        assertEquals(2,merged.value!!.getJSONArray("items").length())
        assertEquals(3,merged.value.getInt("version"))
        val full = CompanionMerge.merge(key,plan(),plan("a","b"),plan("c"))
        assertTrue(full.preserve)
        assertEquals(1,full.value!!.getJSONArray("items").length())
        val deleted = CompanionMerge.merge("memory",null,JSONObject().put("text","offline"),null)
        assertTrue(deleted.preserve)
        assertNull(deleted.value)
    }
}
