package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import org.json.JSONObject

/** One room edit. Native theme values can also be changed by the studio and settings. */
internal class RoomAppearanceUndo(private val edit: JSONObject = JSONObject()) {
    private val uncertain = linkedSetOf<String>()
    private var legacyTheme: ThemePreferenceValues? = null
    private var restoredKnownValue = false

    val hasRoom get() = edit.has("applied")

    fun reviewNotice(): String? {
        if (uncertain.isEmpty()) return null
        val names = uncertain.joinToString("、") { RoomPolicy.fields.getValue(it) }
        val scale = legacyTheme?.float("font_scale")
        val result = if (restoredKnownValue) "已还原能核实的改动。" else ""
        return "${result}旧版只记录调整前的值，无法确认「$names」是否后来改过，已保留未确认的设置和旧还原点。" +
            if (scale != null && "theme" in uncertain) "原字号比例为 $scale，可在聊天外观中核对。" else "请在房间布置中核对。"
    }

    fun captureRoom(current: JSONObject, patch: JSONObject): Boolean {
        val before = JSONObject()
        val applied = JSONObject()
        for (field in RoomPolicy.fields.keys) {
            if (!patch.has(field) || same(current, patch, field)) continue
            if (current.has(field)) before.put(field, current.get(field))
            applied.put(field, patch.get(field))
        }
        if (applied.length() == 0) return false
        edit.put("before", before).put("applied", applied)
        return true
    }

    fun restoreRoom(current: JSONObject) {
        val applied = edit.optJSONObject("applied") ?: return
        val before = edit.getJSONObject("before")
        for (field in RoomPolicy.fields.keys) {
            if (!before.has(field) && !applied.has(field)) continue
            if (!same(current, applied, field)) continue
            if (field != "theme") restoredKnownValue = true
            if (before.has(field)) current.put(field, before.get(field)) else current.remove(field)
        }
    }

    val hasTheme get() = edit.has("theme_applied")

    fun captureTheme(before: ThemePreferenceValues, applied: ThemePreferenceValues): Boolean {
        if (before == applied) return false
        val keys = mutableSetOf<String>()
        fun changed(a: Map<String, *>, b: Map<String, *>) {
            (a.keys + b.keys).filterTo(keys) { a[it] != b[it] }
        }
        changed(before.strings, applied.strings)
        changed(before.booleans, applied.booleans)
        changed(before.ints, applied.ints)
        changed(before.floats, applied.floats)
        for (group in linkedFields) if (group.any { it in keys }) keys.addAll(group)
        edit.put("theme_before", RoomTheme.encode(before.only(keys)))
            .put("theme_applied", RoomTheme.encode(applied.only(keys)))
        return true
    }

    fun restoreTheme(current: ThemePreferenceValues): ThemePreferenceValues {
        val before = RoomTheme.decode(edit.getJSONObject("theme_before"))
        val applied = RoomTheme.decode(edit.getJSONObject("theme_applied"))
        // Keep a later image with its media type and switch, and a later font with its selector.
        val independent = before.withChangesFrom(applied, current)
        val keep = linkedFields.filter { applied.only(it) != current.only(it) }.flatten().toSet()
        val restored = independent.withChangesFrom(independent.only(keep), current.only(keep))
        if (legacyTheme != null) {
            if (restored != current) restoredKnownValue = true
            val keys = applied.strings.keys + applied.booleans.keys + applied.ints.keys + applied.floats.keys
            if (restored.only(keys) != before) uncertain.add("theme")
        }
        return restored
    }

    fun save(point: JSONObject) {
        clear(point)
        point.put("edit_v2", edit)
    }

    companion object {
        private val linkedFields = listOf(
            setOf("background_image_uri", "background_media_type", "use_background_image"),
            setOf("custom_primary_color", "use_custom_colors"),
        ) + listOf("bubble_ai_", "bubble_user_").map { prefix ->
            setOf("system_font_name", "font_type", "use_custom_font", "custom_font_path").map { prefix + it }.toSet()
        }

        private fun ThemePreferenceValues.only(keys: Set<String>) =
            ThemePreferenceValues(strings.filterKeys { it in keys }, booleans.filterKeys { it in keys },
                ints.filterKeys { it in keys }, floats.filterKeys { it in keys })

        private fun same(a: JSONObject, b: JSONObject, key: String) =
            a.has(key) == b.has(key) && InnerStructure.serialized(a.opt(key)) == InnerStructure.serialized(b.opt(key))

        fun clear(point: JSONObject) {
            point.remove("edit_v2")
            point.remove("room")
            point.remove("theme")
        }

        fun load(point: JSONObject, current: JSONObject): RoomAppearanceUndo {
            // SettingsReplica may have replaced any shared room field after a legacy edit.
            // Only cover and the raw theme patch are exclusive to the local room writer.
            if (point.has("room") && point.has("theme")) {
                val before = point.getJSONObject("room")
                val old = RoomTheme.decode(point.getJSONObject("theme"))
                val undo = RoomAppearanceUndo().also { it.legacyTheme = old }
                val local = JSONObject()
                for (field in RoomPolicy.fields.keys) {
                    if (same(before, current, field)) continue
                    if ((field == "cover" || field == "theme") && current.has(field)) local.put(field, current.get(field))
                    else undo.uncertain.add(field)
                }
                undo.captureRoom(before, local)
                val patch = local.optJSONObject("theme")
                if (patch != null) undo.captureTheme(old, RoomTheme.apply(old, patch))
                // A studio edit followed by reapplying the very same room patch leaves no
                // native post-image. Do not silently consume it or overwrite an independent edit.
                else if (current.has("theme") || !undo.hasRoom && undo.uncertain.isEmpty()) undo.uncertain.add("theme")
                return undo
            }
            check(point.has("edit_v2")) { "还没有可还原的外观" }
            return RoomAppearanceUndo(point.getJSONObject("edit_v2"))
        }
    }
}
