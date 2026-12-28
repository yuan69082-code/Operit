package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONArray
import org.json.JSONObject

internal class DreamArchive(private val context: Context) {
    private val store = CompanionStore(context)

    data class Segment(val actor: String, val text: String, val regions: List<String> = emptyList()) {
        fun json() = JSONObject().put("actor", actor).put("text", text).apply { if (regions.isNotEmpty()) put("source_regions", JSONArray(regions)) }
    }

    fun completedEnd(role: String, dream: JSONObject): Int {
        if (dream.optString("storage_kind") == "dream") return 1
        val id = dream.getString("id")
        // Include a committed tail even if a crash preceded the process cursor update.
        var completedEnd = dream.optInt("next_step")
        while (store.activityRead(role, "dream_step", "$id:$completedEnd")?.optString("status") == "completed") completedEnd++
        return completedEnd
    }

    fun segments(role: String, dream: JSONObject, offset: Int = 0, limit: Int = Int.MAX_VALUE): List<Segment> =
        readSegments(role, dream, offset, limit, completedEnd(role, dream))

    private fun readSegments(role: String, dream: JSONObject, offset: Int, limit: Int, completedEnd: Int): List<Segment> {
        if (dream.getString("storage_kind") == "dream") {
            return listOf(Segment("dream", dream.getJSONObject("content").getString("content")))
        }
        val id = dream.getString("id")
        val end = minOf(completedEnd.toLong(), offset.toLong() + limit).toInt()
        val rows = (offset until end).mapNotNull { store.activityRead(role, "dream_step", "$id:$it") }
        return rows.filter { it.optString("status") == "completed" }
            .map { row -> Segment(row.getString("actor"), row.getString("text"), row.optJSONArray("source_regions")?.let { a ->
                (0 until a.length()).map { a.getString(it) }
            }.orEmpty()) }
    }

    fun page(role: String, offset: Int): JSONObject {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        store.readPrivateCategories(role)
        val rows = store.dreamArchivePage(role, offset)
        return JSONObject().put("items", JSONArray(rows.take(8).map(::card)))
            .put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
    }

    fun detail(role: String, kind: String, id: String, offset: Int = 0): JSONObject? {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        require(kind in setOf("dream", "dream_process") && offset >= 0)
        store.readPrivateCategories(role)
        val dream = store.activityRead(role, kind, id) ?: return null
        val rest = SubjectLife(context).rest(role)?.getJSONObject("content")
        val now = System.currentTimeMillis()
        // A saved step can precede its cursor update. Use one boundary for the text and navigation.
        val end = completedEnd(role, dream)
        val page = readSegments(role, dream, offset, 20, end)
        return card(dream).put("subject_turns", end / 2).put("segments", JSONArray(page.map { it.json() }))
            .put("next_segment_offset", if (end > offset.toLong() + 20) offset + 20 else JSONObject.NULL)
            .put("can_resume", kind == "dream_process" && DreamContinuation.canResume(dream, rest, now) &&
                DreamSeries(context).latest(role, dream.getString("rest_session")) == id)
            .put("same_sleep", kind == "dream_process" && DreamContinuation.sameSleep(dream, rest) && !SubjectRestPolicy.due(rest, now))
    }

    private fun card(row: JSONObject): JSONObject {
        val kind = row.getString("storage_kind")
        val original = row.optJSONObject("content")
        val plan = row.optJSONObject("plan")
        val title = when {
            original != null -> original.getString("title")
            plan != null && plan.has("episode") -> "第" + plan.getInt("episode") + " 场 · " +
                (if (plan.has("continue_from")) "接着上场梦" else "重新抽签")
            else -> "参与式梦"
        }
        return JSONObject().put("id", row.getString("id")).put("kind", kind)
            .put("at", row.getLong("at")).put("status", row.optString("status", "saved"))
            .put("design", row.optJSONObject("design")).put("cross_night", row.opt("cross_night"))
            .put("subject_turns", row.optInt("next_step") / 2)
            .put("planned_turns", row.optJSONObject("design")?.optInt("interactions") ?: row.optJSONObject("plan")?.optInt("steps") ?: 0)
            .put("end_reason", row.optString("end_reason")).put("last_error", row.optString("last_error"))
            .put("manual_resume_count", row.optInt("manual_resume_count"))
            .put("next_retry_at", row.optLong("next_retry_at")).put("retry_count", row.optInt("retry_count"))
            .put("content", JSONObject().put("title", title))
    }
}
