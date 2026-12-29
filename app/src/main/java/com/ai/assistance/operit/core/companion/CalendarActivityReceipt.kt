package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONObject

/** A calendar save returns a whole day. Its activity evidence belongs to one appointment. */
internal object CalendarActivityReceipt {
    private val fields = listOf("owner", "date", "slot_id", "plan_version", "source", "zone",
        "activity", "start", "end", "goal", "status")

    /** Attach only to the returned response. The stored plan and other callers' slots are unchanged. */
    fun reservation(role: String, plan: JSONObject, id: String, source: String): JSONObject =
        JSONObject(plan.toString()).put("calendar", true).apply {
            remove("reservation")
            val slot = snapshot(role, plan, plan.getString("date"), id, source)
            if (slot != null) put("reservation", slot)
        }

    private fun snapshot(role: String, plan: JSONObject, date: String, id: String, source: String): JSONObject? {
        if (date.isBlank() || id.isBlank() || source.isBlank() || plan.optString("owner") != role ||
            plan.optString("parent") != "calendar" || plan.optString("id") != date || plan.optString("date") != date ||
            plan.optInt("version") <= 0 || plan.optBoolean("withdrawn")) return null
        val items = plan.optJSONArray("items") ?: return null
        val item = (0 until items.length()).asSequence().mapNotNull { items.optJSONObject(it) }
            .singleOrNull { it.optString("id") == id } ?: return null
        if (item.optString("reservation_source") != source || item.optBoolean("withdrawn") || item.optBoolean("surprise") ||
            item.optBoolean("locked") || item.optBoolean("_calendar_remote")) return null
        if (plan.opt("zone") !is String || item.opt("activity") !is String || item.opt("start") !is Number ||
            item.opt("end") !is Number || item.opt("goal") !is String || item.opt("status") !is String) return null
        return JSONObject().put("owner", role).put("date", date).put("slot_id", id)
            .put("plan_version", plan.getInt("version")).put("source", source).put("zone", plan.getString("zone"))
            .put("activity", item.getString("activity")).put("start", item.getLong("start")).put("end", item.getLong("end"))
            .put("goal", item.getString("goal")).put("status", item.getString("status"))
    }

    enum class State { CANCELLED, NOTHING_TO_CANCEL, PAUSED, SCHEDULED, LEGACY_DAY, UNAVAILABLE }
    data class Summary(val state: State, val title: String, val cancelled: Int? = null,
                       val at: Long? = null, val purpose: String? = null)

    private fun count(value: Any?): Int? = (value as? Number)?.let { n ->
        n.toInt().takeIf { it >= 0 && n.toDouble() == it.toDouble() }
    }

    /** Only an independent schedule can pause. Calendar cancellation reports a count, including zero.
     * A missing or malformed receipt cannot establish either outcome. */
    fun summary(c: JSONObject): Summary {
        val unknown = Summary(State.UNAVAILABLE, "这次安排的结果暂时无法核对")
        if (c.opt("saved") != true) return unknown
        val source = c.optString("schedule_kind")
        val name = when (source) {
            "contact" -> "主动联系"
            "exploration" -> "探索"
            else -> return unknown
        }
        if (c.has("calendar") && c.opt("calendar") !is Boolean) return unknown
        val calendar = c.optBoolean("calendar")
        if (c.has("cancelled")) {
            if (!calendar || c.has("reservation") || c.has("items") ||
                (c.has("source") && c.optString("source") != source) ||
                (!c.has("source") && c.opt("paused") != true)) return unknown
            val n = count(c.opt("cancelled")) ?: return unknown
            return if (n == 0) Summary(State.NOTHING_TO_CANCEL, "当时没有待取消的${name}预约", 0)
            else Summary(State.CANCELLED, "已取消 $n 条${name}预约", n)
        }
        if (calendar && !c.has("reservation")) {
            if (c.optJSONArray("items") == null && !c.optBoolean("legacy_day")) return unknown
            return Summary(State.LEGACY_DAY, "旧回执未单独标明这次${name}预约，请在时间表中核对")
        }
        if (!calendar && c.opt("paused") == true) return Summary(State.PAUSED, "已暂停后续${name}安排")
        if (c.opt("paused") != false) return unknown
        val at = (c.opt("at") as? Number)?.toLong()?.takeIf { it > 0 } ?: return unknown
        if (calendar) {
            val ref = c.optJSONObject("reservation") ?: return unknown
            if (ref.optString("source") != source || ref.optLong("start") != at ||
                ref.optString("goal") != c.optString("purpose") || ref.optBoolean("surprise") ||
                ref.optBoolean("locked") || ref.optBoolean("_calendar_remote")) return unknown
        }
        return Summary(State.SCHEDULED, "已保存的${name}安排", at = at,
            purpose = (c.opt("purpose") as? String)?.takeIf { it.isNotBlank() })
    }

    /** Project for user inspection without rewriting saved evidence or changing tool replies. */
    fun present(role: String, part: JSONObject): JSONObject {
        if (part.optString("owner") != role) return part
        val saved = part.optJSONObject("content") ?: return part
        val kind = part.optString("kind")
        if (kind == "operation" && saved.optString("actual_tool") in setOf("companion_schedule", "companion_explore")) {
            val text = saved.opt("receipt") as? String ?: return part
            if (!text.trimStart().startsWith("{") || !text.contains("\"items\"")) return part
            val day = try { JSONObject(text) } catch (_: org.json.JSONException) { return part }
            if (day.optBoolean("calendar") && day.optJSONArray("items") != null && !day.has("reservation"))
                return JSONObject(part.toString()).apply {
                    getJSONObject("content").put("receipt", "旧回执记录了当天的时间表，未单独标明这次预约。")
                }
            return part
        }
        if (kind != "schedule") return part
        if (saved.optBoolean("calendar") && saved.optJSONArray("items") != null && !saved.has("reservation"))
            return JSONObject(part.toString()).put("content", JSONObject().put("calendar", true)
                .put("schedule_kind", saved.opt("schedule_kind")).put("saved", saved.optBoolean("saved"))
                .put("legacy_day", true).put("purpose", "旧回执未单独标明这次预约，请在时间表中核对。"))
        if (!saved.has("cancelled")) return part
        val receipt = summary(saved)
        if (receipt.cancelled == null) return part
        return JSONObject(part.toString()).apply {
            getJSONObject("content").apply {
                remove("paused")
                put("source", getString("schedule_kind")).put("purpose", receipt.title)
            }
        }
    }

    fun content(role: String, saved: JSONObject): JSONObject {
        if (!saved.optBoolean("calendar")) return JSONObject(saved.toString()).put("saved", true)
        val kind = saved.getString("schedule_kind")
        val out = JSONObject().put("calendar", true).put("schedule_kind", kind).put("saved", true)
        if (saved.has("cancelled")) {
            require(saved.getString("source") == kind && kind in setOf("contact", "exploration"))
            requireNotNull(count(saved.opt("cancelled")))
            // Keep the exact old key order as well as the ID on replay of a zero-count cancellation.
            return JSONObject(saved.toString()).put("saved", true)
        }
        // Use the returned host locator; never infer the new item from order, title or time.
        val ref = saved.getJSONObject("reservation")
        val slot = requireNotNull(snapshot(role, saved, ref.getString("date"), ref.getString("slot_id"), kind))
        require(fields.all { ref.opt(it).toString() == slot.get(it).toString() })
        return out.put("paused", false).put("at", slot.getLong("start"))
            .put("purpose", slot.getString("goal")).put("reservation", slot)
    }

    /** Tool execution also records a technical activity part. Leave the authoritative action
     * and live tool response intact; neither activity part needs to duplicate the whole day. */
    fun operation(role: String, tool: String, text: String): String {
        val source = when (tool) {
            "companion_schedule" -> "contact"
            "companion_explore" -> "exploration"
            else -> return text
        }
        if (!text.trimStart().startsWith("{") || !text.contains("\"reservation\"")) return text
        val result = try { JSONObject(text) } catch (_: org.json.JSONException) { return text }
        if (!result.optBoolean("calendar") || !result.has("reservation")) return text
        val ref = result.optJSONObject("reservation")
        val slot = ref?.let { snapshot(role, result, it.optString("date"), it.optString("slot_id"), source) }
        return JSONObject().put("calendar", true).put("reservation", slot ?: JSONObject.NULL)
            .put("scope", "appointment_only").toString()
    }

    /** User-initiated lookup on IO. Reads the receipt by ID, never a UI-supplied plan or the secret store. */
    fun resolve(context: Context, role: String, partId: String): JSONObject? {
        check(AssistantScope.callerId() == null) { "预约原件仅供用户私域查看" }
        val store = CompanionStore(context)
        return resolve(role, partId) { kind, id -> store.activityRead(role, kind, id) }
    }

    internal fun resolve(role: String, partId: String, read: (String, String) -> JSONObject?): JSONObject? {
        val part = read("activity_part", partId) ?: return null
        val activity = part.optString("activity_id")
        val chat = part.optString("source_chat")
        if (role.isBlank() || activity.isBlank() || chat.isBlank() || part.optString("owner") != role ||
            part.optString("storage_kind") != "activity_part" || part.optString("kind") != "schedule" ||
            part.optString("id") != partId || part.optString("parent") != activity || part.optBoolean("withdrawn")) return null
        val head = read("activity", activity) ?: return null
        if (head.optString("id") != activity || head.optString("owner") != role || head.optString("parent") != "private" ||
            head.optString("source_chat") != chat || head.optBoolean("withdrawn")) return null
        val content = part.optJSONObject("content") ?: return null
        if (!content.optBoolean("saved") || !content.optBoolean("calendar") || content.optBoolean("paused")) return null
        val ref = content.optJSONObject("reservation") ?: return null
        val date = ref.optString("date")
        val id = ref.optString("slot_id")
        val source = ref.optString("source")
        val version = ref.optInt("plan_version")
        if (date.isBlank() || id.isBlank() || version <= 0 || source !in setOf("contact", "exploration") ||
            ref.optString("owner") != role || content.optString("schedule_kind") != source ||
            fields.any { ref.isNull(it) } || ref.optBoolean("surprise") || ref.optBoolean("locked") ||
            content.optLong("at") != ref.optLong("start") || content.optString("purpose") != ref.optString("goal")) return null
        val original = JSONObject().apply { for (name in fields) put(name, ref.get(name)) }
        val result = JSONObject().put("state", "unavailable").put("original", original)
        val plan = read("private_time_plan", date) ?: return result
        val current = snapshot(role, plan, date, id, source) ?: return result
        // A newer daily revision may only be a delivery or another appointment's edit.
        val changed = fields.any { it != "plan_version" && original.get(it).toString() != current.get(it).toString() }
        val revision = current.getInt("plan_version")
        if (revision < version || revision == version && changed) return result
        return result.put("current", current).put("state", when {
            changed -> "slot_changed"
            revision > version -> "plan_changed"
            else -> "matched"
        })
    }
}
