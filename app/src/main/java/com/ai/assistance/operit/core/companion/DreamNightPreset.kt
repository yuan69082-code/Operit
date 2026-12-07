package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** User configuration only. It is not a subject memory, tool result or report field. */
internal class DreamNightPreset(context: Context) {
    private val store = CompanionStore(context)
    private fun scope(role: String): String {
        SubjectStateBoundary.scope(role, "internal-state") // Validate the existing assistant identity.
        return "dream-night:$role"
    }

    fun read(role: String): JSONObject? {
        require(AssistantScope.callerId() == null) { "梦境预定仅供用户设置" }
        return store.read(scope(role)).optJSONObject("preset")
    }

    fun save(role: String, date: LocalDate, material: String, theme: String, intensity: String, rhythm: String,
             now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): JSONObject {
        require(AssistantScope.callerId() == null) { "梦境预定仅供用户设置" }
        require(material.isNotBlank() && material.length <= 1200) { "梦境素材请填写 1～1200 字，原文会完整保留" }
        require(theme in DreamDesign.themes && intensity in DreamDesign.intensities && rhythm in DreamDesign.rhythms)
        val from = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val until = date.plusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        require(until > now) { "这个夜晚已结束，请选择新的日期" }
        val preset = JSONObject().put("id", UUID.randomUUID().toString()).put("night_date", date.toString())
            .put("valid_from", from).put("expires_at", until).put("saved_at", now).put("status", "pending")
            .put("selection", JSONObject().put("material", material).put("theme", theme)
                .put("intensity", intensity).put("rhythm", rhythm))
        store.update(scope(role)) { data ->
            val current = data.optJSONObject("preset")
            check(current == null || current.optString("status") != "used" || current.optString("night_date") != date.toString()) {
                "这一晚的预定已经取用，不能改写正在进行或已保存的梦；可预定其他日期"
            }
            data.put("preset", preset)
        }
        return preset
    }

    fun cancel(role: String, id: String) {
        require(AssistantScope.callerId() == null) { "梦境预定仅供用户设置" }
        store.update(scope(role)) { data ->
            val row = requireNotNull(data.optJSONObject("preset")) { "预定已不存在" }
            check(row.getString("id") == id && row.getString("status") == "pending") { "预定已变更或已取用，请刷新" }
            row.put("status", "cancelled")
        }
    }

    /** Freeze before generation. The receipt survives process death and explicit retry. */
    fun claim(role: String, process: String, sleepStartedAt: Long, now: Long = System.currentTimeMillis()): JSONObject? {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        var selected: JSONObject? = null
        store.update(scope(role)) { data ->
            val receipt = data.optJSONObject("receipt")
            if (receipt?.optString("process") == process) {
                selected = JSONObject(receipt.getJSONObject("selection").toString())
                return@update
            }
            val row = data.optJSONObject("preset") ?: return@update
            if (row.optString("status") != "pending" || now < row.getLong("valid_from") ||
                now >= row.getLong("expires_at") || sleepStartedAt < row.getLong("valid_from")) return@update
            selected = JSONObject(row.getJSONObject("selection").toString())
            row.put("status", "used").put("used_at", now).put("process", process)
            data.put("receipt", JSONObject().put("process", process).put("selection", selected))
        }
        return selected
    }

    companion object {
        fun tonight(now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): LocalDate {
            val local = Instant.ofEpochMilli(now).atZone(zone)
            return if (local.hour < 6) local.toLocalDate().minusDays(1) else local.toLocalDate()
        }
    }
}
