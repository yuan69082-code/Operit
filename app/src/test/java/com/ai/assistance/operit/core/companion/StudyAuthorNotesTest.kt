package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StudyAuthorNotesTest {
    private val book = JSONObject("""{"id":"work","author":"me","section":"writing","chapters":[
        {"id":"a","author":"me","published":true,"version":"v2","history":["v1"]},
        {"id":"b","author":"me","published":true,"version":"v3","history":[]},
        {"id":"c","author":"user","published":false,"version":"draft","history":[]}
    ]}""")
    private val notes = JSONObject()
    private fun desk(role: String = "me", source: JSONObject = book) = StudyAuthorNotes(role, source) { version ->
        check(version != "draft")
        JSONObject().put("author", "me").put("version", version).put("text", "很长".repeat(500) + "🐱" + "末".repeat(599))
    }
    private fun entry(id: String, text: String, chapter: String? = null, version: String? = null) =
        JSONObject().put("operation_id", id).put("intent", text).put("chapter", chapter).put("version", version)

    @Test fun onlyTheActualWriterCanUseTheDesk() {
        assertThrows(IllegalArgumentException::class.java) { desk("other") }
        assertThrows(IllegalArgumentException::class.java) { desk("user", JSONObject(book.toString()).put("author", "user")) }
        assertThrows(IllegalArgumentException::class.java) { desk(source = JSONObject(book.toString()).put("section", "reading")) }
        for (entry in listOf(entry("a","想法","missing"), entry("a","想法","c"),
                entry("a","想法","a","v3"), entry("a","想法",null,"v1"))) {
            assertThrows(IllegalArgumentException::class.java) { desk().append(notes, entry, 1) }
        }
        assertEquals(0, notes.length())
    }

    @Test fun explicitFieldsOnlyAndDiscardedIdeasKeepTheirReasons() {
        for (bad in listOf(entry("x","<think>隐式</think>"), entry("x","").put("thinking","隐式"),
                entry("x","想法").put("discarded","失忆线"), entry("x","想法").put("reason","没有对应方向"),
                entry("x","想法").put("next", JSONArray()), entry("x", "太".repeat(1201)))) {
            assertThrows(IllegalArgumentException::class.java) { desk().append(notes, bad, 1) }
        }
        assertEquals(0, notes.length())
        val good = entry("y","想法").put("discarded","失忆线").put("reason","和上一章冲突")
            .put("foreshadowing","窗上的猫爪").put("next","回到诊所")
        desk().append(notes,good,2)
        val saved = desk().history(notes, JSONObject(), 0).getJSONArray("items").getJSONObject(0)
        assertEquals("和上一章冲突", saved.getString("reason"))
        assertEquals("窗上的猫爪", saved.getString("foreshadowing"))
        assertEquals("回到诊所", saved.getString("next"))
    }

    @Test fun appendIsIdempotentAndHistorySurvivesChangesOfMind() {
        val first = entry("op1","原先", "a", "v1")
        val bookBefore = book.toString()
        val saved = desk().append(notes, first, 100)
        assertEquals(saved.toString(), desk().append(notes, JSONObject(first.toString()), 101).toString())
        assertFalse(saved.toString().contains("原先"))
        assertThrows(IllegalArgumentException::class.java) { desk().append(notes, entry("op1","不同内容","a","v1"), 102) }
        repeat(4) { desk().append(notes, entry("op${it + 2}", "决定$it","a","v2"), 103L + it) }
        val all = desk().history(notes, JSONObject(), 0)
        assertEquals(5, all.getInt("total"))
        assertEquals(3, all.getInt("next_offset"))
        assertEquals("决定3", all.getJSONArray("items").getJSONObject(0).getString("intent"))
        val old = desk().history(notes, JSONObject().put("chapter","a").put("version","v1"), 0)
        assertEquals("原先", old.getJSONArray("items").getJSONObject(0).getString("intent"))
        assertEquals(bookBefore, book.toString())
    }

    @Test fun continuationSelectsOnlyThisBookChapterAndCurrentDraftWithinBudget() {
        val d = desk()
        d.append(notes, entry("w","整本"), 1)
        d.append(notes, entry("a","章计划","a"), 2)
        d.append(notes, entry("old","旧版","a","v1"), 3)
        d.append(notes, entry("new","本版" + "长".repeat(850),"a","v2"), 4)
        d.append(notes, entry("b","另一章","b","v3"), 5)
        val current = d.continuation(notes, JSONObject().put("chapter","a"))
        assertTrue(current.getBoolean("writer_only"))
        assertEquals("v2", current.getString("version"))
        assertTrue(current.getString("tail").length <= 600)
        assertFalse(current.getString("tail").first().isLowSurrogate())
        val preview = current.getJSONArray("notes").toString()
        assertTrue(preview.contains("整本") && preview.contains("章计划") && preview.contains("本版"))
        assertFalse(preview.contains("另一章") || preview.contains("旧版"))
        assertTrue(preview.length < 850)
        assertEquals("v3", d.continuation(notes, JSONObject()).getString("version"))
        assertEquals(0, d.continuation(JSONObject(), JSONObject()).getJSONArray("notes").length())
    }
}
