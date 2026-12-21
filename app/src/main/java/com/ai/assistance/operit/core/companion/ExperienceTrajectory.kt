package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** A compact current view and pointers into existing category versions, never a second journal. */
internal object ExperienceTrajectory {
    fun apply(old: JSONObject?, action: JSONObject, content: JSONObject, now: Long) {
        val previous = old?.optJSONObject("content")
        val subject = action.optJSONObject("subject")
        if (subject != null) {
            SubjectContracts.expect(action.getString("kind") == "experience", "subject", "EXPERIENCE_REQUIRED", "对象概况保存在experience，方向继续通过related关联。")
            SubjectContracts.fields(subject, setOf("kind", "label", "identity"), "subject")
            SubjectContracts.choice(subject, "kind", setOf("person", "preference", "matter"), "subject.kind")
            SubjectContracts.text(subject, "label", 160, path = "subject.label")
            SubjectContracts.text(subject, "identity", 600, path = "subject.identity")
            val before = previous?.optJSONObject("subject")
            SubjectContracts.expect(before == null || before.getString("identity") == subject.getString("identity"),
                "subject.identity", "SUBJECT_IDENTITY_CHANGED", "稳定ID不能换成人名相同的另一个对象；为另一个对象另建记录。")
            content.put("subject", JSONObject(subject.toString()))
        } else if (previous?.has("subject") == true) content.put("subject", previous.getJSONObject("subject"))
        if (!content.has("subject") && previous?.has("trajectory") != true) return
        val points = previous?.optJSONArray("trajectory") ?: JSONArray()
        val list = (0 until points.length()).map { points.getJSONObject(it) }.toMutableList()
        val development = action.optJSONObject("development")
        val changed = previous == null || listOf("text", "status", "uncertainty").any {
            previous.optString(it) != content.optString(it)
        } || development != null
        if (changed) {
            list += JSONObject().put("version", (old?.optInt("version") ?: 0) + 1)
                .put("recorded_at", now).put("event_at", development?.opt("happened_at") ?: JSONObject.NULL)
                .put("kind", development?.optString("kind") ?: "understanding")
                .put("event_id", development?.optString("event_id") ?: JSONObject.NULL)
                .put("understanding", content.getString("text").take(240))
        }
        // Keep first, recent and intervening turns visible. Complete versions remain pageable.
        val selected = if (list.size <= 6) list else (listOf(list.first()) +
            list.filter { it.optString("kind") in setOf("correction", "repair") }.takeLast(2) + list.takeLast(3))
            .distinctBy { it.getInt("version") }.sortedBy { it.getInt("version") }
        content.put("trajectory", JSONArray(selected)).put("trajectory_complete", list.size <= 6 && previous?.optBoolean("trajectory_complete", true) != false)
    }

    fun brief(content: JSONObject): String {
        if (!content.has("subject")) return ""
        val subject = content.getJSONObject("subject")
        val points = content.optJSONArray("trajectory") ?: JSONArray()
        val all = (0 until points.length()).map { points.getJSONObject(it) }
        val selected = listOfNotNull(all.firstOrNull(), all.dropLast(1).lastOrNull {
            it.optString("kind") in setOf("correction", "repair", "explanation")
        }, all.lastOrNull()).distinctBy { it.getInt("version") }
        return "subject: ${subject.getString("label").take(80)} (${subject.getString("identity").take(120)})\n" +
            selected.joinToString("\n") { point ->
                val perspective = if (point === all.last()) "当前理解" else "当时理解"
                "v${point.getInt("version")} ${point.getString("kind")} event_at=${point.opt("event_at")} recorded_at=${point.getLong("recorded_at")} $perspective ${point.getString("understanding").take(90)}"
            } + "\n历程为版本指针和节选；recorded_at不是发生时间，完整历史用category_versions。\n"
    }
}
