package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RoomRecordPolicyTest {
    private fun oldEntry() = JSONObject().put("id", "old-reading").put("updated", 4L)
        .put("note", "我的旧随记").put("user_note", "旧批注").put("noted_at", 3L)

    @Test fun missingAddTimeStaysUnknownAndDistinctFromAnActualTimestamp() {
        val old = oldEntry()
        val original = old.toString()
        val preview = RoomRecordPolicy.userNotePreview(old)
        val proof = RoomRecordPolicy.proof("entry", old)
        assertEquals(original, old.toString())
        assertFalse(RoomRecordPolicy.allows("entry", old, "assistant", true))
        for (time in listOf(0L, 4L)) {
            val dated = oldEntry().put("added", time)
            assertNotEquals(preview, RoomRecordPolicy.userNotePreview(dated))
            assertNotEquals(proof, RoomRecordPolicy.proof("entry", dated))
        }
    }

    @Test fun onlyUserFieldChangesOrReplacementInvalidateThePreview() {
        val row = oldEntry()
        val before = RoomRecordPolicy.userNotePreview(row)
        row.put("note", "新随记").put("ai_note_at", 9L).put("noted_at", 9L).put("updated", 9L)
        assertEquals(before, RoomRecordPolicy.userNotePreview(row))
        for ((field, value) in mapOf("user_note" to "改写", "user_note_at" to 9L, "user_note_edit_id" to "changed",
            "_removed_user_note" to 0L, "entry_instance" to "another", "id" to "other")) {
            assertNotEquals(before, RoomRecordPolicy.userNotePreview(oldEntry().put(field, value)))
        }
    }
}
