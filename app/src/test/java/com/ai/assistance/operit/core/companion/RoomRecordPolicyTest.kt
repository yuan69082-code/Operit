package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class RoomRecordPolicyTest {
    private val id = "02bd94e2-90dd-4d2f-8ddf-5f86b75c64dd"
    private fun diary(role: String = "a") = JSONObject().put("id", id).put("owner", role)
        .put("author", role).put("edited_by", role).put("created", 7L).put("version", 2L)
        .put("date", "2026-12-28").put("title", "合成标题").put("text", "明年三月份自由")
    private fun entry() = JSONObject().put("id", "1".repeat(64)).put("owner", "a")
        .put("added", 500L).put("added_by", "a").put("note", "合成随记").put("ai_note_at", 501L)
        .put("user_note", "合成批注").put("user_note_at", 502L)
    private fun marker(kind: String, row: JSONObject, ai: Boolean) =
        RoomRecordPolicy.marker(kind, row, "a", ai, RoomRecordPolicy.proof(kind, row))

    @Test fun markerHasNoOriginalAndNewerOrDifferentHeadIsSafe() {
        val marker = marker("diary", diary(), true)
        for (word in listOf("合成", "明年", "owner", "author", "text", "title")) assertFalse(marker.toString().contains(word))
        val replay = JSONObject(marker.toString())
        assertTrue(RoomRecordPolicy.applies(replay, diary("other-local-id"), "other-local-id"))
        assertFalse(RoomRecordPolicy.applies(replay, diary().put("version", 3), "a"))
        assertFalse(RoomRecordPolicy.applies(replay, diary().put("text", "并发修改"), "a"))
        assertFalse(RoomRecordPolicy.applies(replay, diary().put("created", 12L), "a"))
        assertFalse(RoomRecordPolicy.applies(replay, diary("b"), "a"))
        assertTrue(runCatching { RoomRecordPolicy.key(marker.put("body", "伪造")) }.isFailure)
    }

    @Test fun actorCannotRemoveOthersNotesOrHumanDiary() {
        assertTrue(runCatching { marker("diary", diary().put("author", "user"), true) }.isFailure)
        assertTrue(runCatching { marker("diary", diary().put("edited_by", "user"), true) }.isFailure)
        assertTrue(runCatching { marker("note", entry(), false) }.isFailure)
        assertTrue(runCatching { marker("user_note", entry(), true) }.isFailure)
        assertTrue(runCatching { marker("entry", entry(), true) }.isFailure)
        assertTrue(RoomRecordPolicy.applies(marker("user_note", entry(), false), entry().put("note", "新随记"), "a"))
        assertTrue(RoomRecordPolicy.applies(marker("note", entry(), true), entry().put("user_note", "新批注"), "a"))
        assertFalse(RoomRecordPolicy.applies(marker("entry", entry(), false), entry().put("added", 1L), "a"))
    }

    @Test fun lowerNumbersAndEarlierClocksDoNotProveAncestry() {
        val old = diary()
        val left = JSONObject(old.toString())
        val right = JSONObject(old.toString())
        for (copy in listOf(left, right)) {
            RoomRecordPolicy.advance(copy, "diary")
            copy.put("version", 3).put("text", "两边独立写下相同文字")
        }
        val known = JSONObject(left.toString())
        RoomRecordPolicy.advance(left, "diary")
        left.put("version", 4).put("text", "只在甲端")
        val proofs = RoomRecordPolicy.markers("diary", left, "a", false, RoomRecordPolicy.proof("diary", left))
        fun matches(row: JSONObject) = proofs.any { RoomRecordPolicy.applies(it, row, "a") }
        assertTrue(matches(left))
        assertTrue(matches(known))
        assertTrue(matches(old))
        assertFalse(matches(right))
        assertFalse(matches(diary().put("version", 1).put("text", "从未见过的旧稿")))
        assertFalse(RoomRecordPolicy.applies(marker("diary", left, false), old, "a"))
        assertFalse(proofs.toString().contains("甲端"))
        assertFalse(RoomRecordPolicy.publicRow(left).has("_room_parents"))
        assertFalse(RoomRecordPolicy.archiveCopy(left).has("_room_parents"))
    }

    @Test fun onlyObservedVersionsOfTheSameNoteAreRemoved() {
        val old = entry()
        val a = JSONObject(old.toString())
        val b = JSONObject(old.toString())
        RoomRecordPolicy.advance(a, "user_note")
        RoomRecordPolicy.advance(b, "user_note")
        a.put("user_note", "甲").put("user_note_at", 650L)
        b.put("user_note", "乙").put("user_note_at", 600L)
        val proofs = RoomRecordPolicy.markers("user_note", a, "a", false, RoomRecordPolicy.proof("user_note", a))
        fun matches(row: JSONObject) = proofs.any { RoomRecordPolicy.applies(it, row, "a") }
        assertTrue(matches(a))
        assertTrue(matches(old))
        assertFalse(matches(b))
        assertFalse(matches(b.put("user_note", "甲").put("user_note_at", 650L)))
        assertFalse(matches(JSONObject(a.toString()).put("entry_instance", "independent")))
        assertFalse(RoomRecordPolicy.applies(marker("entry", a, false), entry(), "a"))
        assertTrue(matches(JSONObject(a.toString()).put("note", "乙端新填助手随记")))
    }

    @Test fun datesUseTheAuthoredDiaryDateAndDoNotInventBareYears() {
        val result = RoomRecordPolicy.normalize("明年三月份自由", authoredOn = LocalDate.of(2026, 12, 28))
        assertTrue(result.contains("2027年"))
        assertEquals("三月份自由", RoomRecordPolicy.normalize("三月份自由"))
        assertTrue(runCatching { RoomRecordPolicy.normalize("6月23号见面") }.isFailure)
        assertEquals("6月23号原话", RoomRecordPolicy.normalize("6月23号原话", "6月23号原话"))
    }

    @Test fun independentFieldsReplayRestoreAndRejectABAOrNewRole() {
        val original = diary()
        fun snapshot(field: String) = RoomRecordPolicy.snapshot(original, "diary", field, "a:1")
        val text = snapshot("text")
        val title = snapshot("title")
        var writes = 0
        val next = RoomRecordPolicy.revise(original, "diary", "text", "a:1", text, "2027年三月份自由", "one") { writes++ }
        assertEquals(next, RoomRecordPolicy.revise(original, "diary", "text", "a:1", text, "2027年三月份自由", "one") { writes++ })
        assertEquals(1, writes)
        assertEquals(title, snapshot("title"))
        assertNotNull(RoomRecordPolicy.revise(original, "diary", "text", "a:1", snapshot("text"), text.text, "undo") { writes++ })
        assertEquals(text.text, original.getString("text"))
        assertNull(RoomRecordPolicy.revise(original, "diary", "text", "a:1", text, "覆盖", "old") { fail() })
        assertNull(RoomRecordPolicy.revise(original, "diary", "title", "a:2", title, "覆盖", "new") { fail() })
        assertFalse(RoomRecordPolicy.publicRow(original).toString().contains("_room_"))
    }
}
