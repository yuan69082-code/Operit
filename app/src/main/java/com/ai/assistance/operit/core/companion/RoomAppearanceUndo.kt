package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import org.json.JSONObject

/** One room edit. Native theme values can also be changed by the studio and settings. */
internal class RoomAppearanceUndo(private val edit: JSONObject = JSONObject()) {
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
        return independent.withChangesFrom(independent.only(keep), current.only(keep))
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
            // Older releases only saved the pre-image. Keep their room restore; infer native
            // changes only from a changed raw room patch, never the whole previous theme.
            if (point.has("room") && point.has("theme")) {
                val before = point.getJSONObject("room")
                val undo = RoomAppearanceUndo(JSONObject().put("before", before).put("applied", JSONObject(current.toString())))
                if (!same(before, current, "theme")) current.optJSONObject("theme")?.let { patch ->
                    val old = RoomTheme.decode(point.getJSONObject("theme"))
                    undo.captureTheme(old, RoomTheme.apply(old, patch))
                }
                return undo
            }
            check(point.has("edit_v2")) { "还没有可还原的外观" }
            return RoomAppearanceUndo(point.getJSONObject("edit_v2"))
        }
    }
}
