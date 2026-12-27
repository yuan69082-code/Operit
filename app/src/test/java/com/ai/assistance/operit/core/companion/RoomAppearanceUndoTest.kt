package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomAppearanceUndoTest {
    private fun reopen(undo: RoomAppearanceUndo, room: JSONObject = JSONObject()): RoomAppearanceUndo {
        val point = JSONObject()
        undo.save(point)
        return RoomAppearanceUndo.load(JSONObject(point.toString()), room)
    }

    @Test fun roomOnlyRestoresChangedFieldsThatStillMatchAndNeverTouchesGrants() {
        val room = JSONObject().put("title", "一").put("subtitle", "旧寄语").put("ai_decorate", true)
        val patch = JSONObject().put("title", "二").put("cover", "新增").put("subtitle", "旧寄语")
        val undo = RoomAppearanceUndo()
        assertTrue(undo.captureRoom(room, patch))
        RoomPolicy.apply(room, patch, true, 1)
        room.put("title", "同步来的新名").put("subtitle", "同步来的新寄语")
            .put("locks", JSONArray(listOf("title"))).put("ai_decorate", false)
        val saved = reopen(undo, room)
        assertFalse(saved.hasTheme)
        saved.restoreRoom(room)
        assertFalse(room.has("cover"))
        assertEquals("同步来的新名", room.getString("title"))
        assertEquals("同步来的新寄语", room.getString("subtitle"))
        assertFalse(room.getBoolean("ai_decorate"))
        assertTrue(RoomPolicy.locked(room, "title"))
    }

    @Test fun structuralEqualityIgnoresObjectKeyOrderButHonorsOrderedDates() {
        val day = JSONObject().put("date", "2026-12-27").put("title", "冬日")
        val sameDay = JSONObject().put("title", "冬日").put("date", "2026-12-27")
        val other = JSONObject().put("date", "2026-12-28").put("title", "周一")
        fun dates(vararg values: JSONObject) = JSONObject().put("dates", JSONArray(values.toList()))
        val undo = RoomAppearanceUndo()
        assertFalse(undo.captureRoom(dates(day), dates(sameDay)))
        assertTrue(undo.captureRoom(dates(day), dates(day, other)))
        val current = dates(other, sameDay)
        reopen(undo).restoreRoom(current)
        assertEquals(2, current.getJSONArray("dates").length())
        val unchanged = dates(sameDay, other)
        reopen(undo).restoreRoom(unchanged)
        assertEquals(1, unchanged.getJSONArray("dates").length())
    }

    @Test fun sameNativeFieldEditedLaterWinsAndUnrelatedFieldsAreNotRecorded() {
        val old = ThemePreferenceValues().withFloat("font_scale", 1f).withString("chat_style", "bubble")
            .withString("custom_chat_title", "不应保存在还原点")
        val edited = old.withFloat("font_scale", 1.3f).withString("chat_style", "cursor")
        val undo = RoomAppearanceUndo()
        assertFalse(undo.captureTheme(old, old))
        assertTrue(undo.captureTheme(old, edited))
        val point = JSONObject()
        undo.save(point)
        assertFalse(point.toString().contains("custom_chat_title"))
        val latest = edited.withFloat("font_scale", 1.1f).withString("custom_chat_title", "新标题")
        assertEquals(latest.withString("chat_style", "bubble"), reopen(undo).restoreTheme(latest))
    }

    @Test fun imageAndFontSelectorsStayWithLaterIndependentChoices() {
        val old = ThemePreferenceValues().withBoolean("use_background_image", false)
            .withString("background_media_type", "video").withString("bubble_ai_font_type", "custom")
            .withString("bubble_ai_system_font_name", "default").withBoolean("bubble_ai_use_custom_font", false)
        val patch = JSONObject().put("background_image_uri", "room").put("use_background_image", true)
            .put("bubble_ai_system_font_name", "serif").put("font_scale", 1.2)
        val edited = RoomTheme.apply(old, patch)
        val undo = RoomAppearanceUndo()
        undo.captureTheme(old, edited)
        assertEquals(old, reopen(undo).restoreTheme(edited))
        val latest = edited.withString("background_image_uri", "studio")
            .withString("bubble_ai_system_font_name", "monospace")
        assertEquals(latest.copy(floats = emptyMap()), reopen(undo).restoreTheme(latest))
    }

    @Test fun legacyCannotTreatAnIndependentRoomNameAsItsOwnEdit() {
        val raw = JSONObject().put("font_scale", 1.3)
        val old = JSONObject().put("title", "原名").put("theme", raw)
        val current = JSONObject(old.toString()).put("title", "改名").put("ai_diary", true)
        val legacy = JSONObject().put("room", old).put("theme", RoomTheme.encode(ThemePreferenceValues()))
        val undo = RoomAppearanceUndo.load(legacy, current)
        assertFalse(undo.hasTheme)
        undo.restoreRoom(current)
        assertEquals("改名", current.getString("title"))
        assertTrue(undo.reviewNotice().orEmpty().contains("房间名字"))
        assertTrue(current.getBoolean("ai_diary"))
    }

    @Test fun legacyChangedThemeRestoresItsActualPatchOnly() {
        val old = ThemePreferenceValues().withFloat("font_scale", 1f).withString("chat_style", "bubble")
        val legacy = JSONObject().put("room", JSONObject()).put("theme", RoomTheme.encode(old))
        val patch = JSONObject().put("chat_style", "cursor").put("font_scale", 1.2)
        val current = JSONObject().put("theme", patch)
        val undo = RoomAppearanceUndo.load(legacy, current)
        val edited = RoomTheme.apply(old, patch)
        assertEquals(old, undo.restoreTheme(edited))
        val latest = edited.withFloat("font_scale", 1.4f).withBoolean("toolbar_transparent", true)
        assertEquals(latest.withString("chat_style", "bubble"), undo.restoreTheme(latest))
    }

    @Test fun legacyRestoresProvableCoverAndPreservesAnIndependentName() {
        val old = JSONObject().put("title", "原名").put("cover", "原封面")
        val current = JSONObject().put("title", "已同步的名字").put("cover", "本机新封面")
        val legacy = JSONObject().put("room", old).put("theme", RoomTheme.encode(ThemePreferenceValues()))
        val undo = RoomAppearanceUndo.load(legacy, current)
        current.put("title", "还原时同步到的新名")
        undo.restoreRoom(current)
        assertEquals("原封面", current.getString("cover"))
        assertEquals("还原时同步到的新名", current.getString("title"))
        assertTrue(undo.reviewNotice().orEmpty().contains("已还原能核实的改动"))
    }

    @Test fun sameRawPatchCannotProveANativeReapplyButNewPointCan() {
        val raw = JSONObject().put("font_scale", 1.3)
        val room = JSONObject().put("theme", raw)
        val original = ThemePreferenceValues().withFloat("font_scale", 1.1f)
        val old = JSONObject().put("room", room).put("theme", RoomTheme.encode(original))
        val pending = RoomAppearanceUndo.load(old, JSONObject(room.toString()))
        assertFalse(pending.hasTheme)
        assertFalse(pending.hasRoom)
        assertTrue(pending.reviewNotice().orEmpty().contains("1.1"))
        val current = RoomTheme.apply(original, raw)
        val precise = RoomAppearanceUndo()
        assertTrue(precise.captureTheme(original, current))
        assertFalse(precise.captureRoom(room, JSONObject(room.toString())))
        assertEquals(original, reopen(precise).restoreTheme(current))
    }
}
