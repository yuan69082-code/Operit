package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONObject
import org.json.JSONArray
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

    fun isEnabled(role: String): Boolean {
        require(AssistantScope.callerId() == null) { "梦境预定仅供用户设置" }
        return enabled(store.read(scope(role)))
    }

    fun setEnabled(role: String, enabled: Boolean) {
        require(AssistantScope.callerId() == null) { "梦境预定仅供用户设置" }
        store.update(scope(role)) { it.put("enabled", enabled) }
    }

    // Published pending reservations were active before this switch existed.
    private fun enabled(data: JSONObject): Boolean = if (data.has("enabled")) data.getBoolean("enabled")
        else data.optJSONObject("preset")?.optString("status") == "pending"

    fun save(role: String, date: LocalDate?, material: String, theme: String, intensity: String, rhythm: String,
             now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(),
             forceDream: Boolean = false, selected: List<JSONObject> = emptyList(),
             sourceKinds: Set<String> = DreamMaterialCatalog.kinds.keys, expectedId: String? = null,
             interactions: Int? = null, roundDirections: Map<Int, String>? = null, enabled: Boolean = true): JSONObject {
        require(AssistantScope.callerId() == null) { "梦境预定仅供用户设置" }
        require(material.length <= 1200) { "主线最多1200字，原文会完整保留" }
        require(sourceKinds.all { it in DreamMaterialCatalog.kinds })
        require(roundDirections != null || material.isNotBlank() || selected.isNotEmpty() || sourceKinds.isNotEmpty()) { "请选择素材来源、原文片段或填写主线" }
        require(selected.size <= 4 && selected.sumOf { it.optString("text").length } <= 3200) { "固定素材最多4段、合计3200字" }
        selected.forEach {
            require(it.getString("owner") == role && it.getString("kind") in DreamMaterialCatalog.kinds)
            require(it.getString("text").isNotBlank() && it.getString("text").length <= 1200)
            require(it.has("locator") && it.has("source_hash"))
        }
        require(theme in DreamDesign.themes && intensity in DreamDesign.intensities && rhythm in listOf("short", "medium", "long", "custom"))
        require(interactions == null || interactions in 1..Int.MAX_VALUE / 2) { "梦境次数须为可用的正整数" }
        require(rhythm != "custom" || interactions != null) { "请填写梦境次数" }
        val from = date?.atTime(12, 0)?.atZone(zone)?.toInstant()?.toEpochMilli()
        val until = date?.plusDays(1)?.atTime(12, 0)?.atZone(zone)?.toInstant()?.toEpochMilli()
        require(until == null || until > now) { "这个夜晚已结束，请选择新的日期" }
        val preset = JSONObject().put("id", UUID.randomUUID().toString()).put("timing", if (date == null) "next" else "date")
            .put("night_date", date?.toString() ?: JSONObject.NULL).put("force_dream", forceDream)
            .put("saved_at", now).put("status", "pending")
            .put("selection", JSONObject().put("material", material).put("theme", theme)
                .put("intensity", intensity).put("rhythm", rhythm).put("selected", JSONArray(selected))
                .put("source_kinds", JSONArray(sourceKinds.toList())).apply {
                    if (interactions != null) put("interactions", interactions)
                    if (roundDirections != null) put(DreamRoundDirections.FIELD, DreamRoundDirections.json(roundDirections))
                })
        if (from != null) preset.put("valid_from", from).put("expires_at", until)
        store.update(scope(role)) { data ->
            val current = data.optJSONObject("preset")
            if (expectedId != null) check(current != null && current.optString("id") == expectedId && current.optString("status") == "pending") {
                "预定已更新或已取用，请刷新后再保存"
            }
            check(date == null || current == null || current.optString("status") != "used" || current.optString("night_date") != date.toString()) {
                "这一晚的预定已经取用，不能改写正在进行或已保存的梦；可预定其他日期"
            }
            data.put("preset", preset).put("enabled", enabled)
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
            if (!enabled(data)) return@update
            val row = data.optJSONObject("preset") ?: return@update
            if (!eligible(row, sleepStartedAt, now)) return@update
            selected = JSONObject(row.getJSONObject("selection").toString())
            row.put("status", "used").put("used_at", now).put("process", process)
            data.put("receipt", JSONObject().put("process", process).put("selection", selected))
        }
        return selected
    }

    /** Admission only: no extra wake or retry, and never modifies a sleep already underway. */
    fun requiresDream(role: String, sleepStartedAt: Long, now: Long): Boolean {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        val data = store.read(scope(role))
        if (!enabled(data)) return false
        val row = data.optJSONObject("preset") ?: return false
        return row.optBoolean("force_dream") && sleepStartedAt >= row.optLong("saved_at") && eligible(row, sleepStartedAt, now)
    }

    private fun eligible(row: JSONObject, sleepStartedAt: Long, now: Long): Boolean {
        if (row.optString("status") != "pending") return false
        if (row.optString("timing") == "next") return now >= row.getLong("saved_at")
        // Published date-bound reservations keep their original noon-to-noon validity.
        return now >= row.getLong("valid_from") && now < row.getLong("expires_at") && sleepStartedAt >= row.getLong("valid_from")
    }

    companion object {
        fun tonight(now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): LocalDate {
            val local = Instant.ofEpochMilli(now).atZone(zone)
            return if (local.hour < 6) local.toLocalDate().minusDays(1) else local.toLocalDate()
        }
    }
}
