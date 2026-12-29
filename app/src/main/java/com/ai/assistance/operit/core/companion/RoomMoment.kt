package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/** A room view on a private window, never an input to scheduling or inference.
 * A calendar window and an actual choice to rest can coexist. Keep both observations. */
internal data class RoomMoment(
    val role: String,
    val chat: String,
    val observedAt: Long,
    val zone: ZoneId,
    val internalEnabled: Boolean,
    val rest: Rest?,
    val feelings: List<Feeling>,
    val concerns: List<Reference>,
    val appointments: List<Appointment>,
    val nextBoundaryAt: Long
) {
    data class Reference(val kind: String, val id: String, val version: Long)
    data class Rest(val reference: Reference, val state: String, val mode: String?, val due: Boolean)
    data class Feeling(val reference: Reference, val category: String, val recordedAt: Long,
                       val original: Double?, val projected: Double?)
    data class Appointment(val date: String, val slotId: String, val planVersion: Long, val activity: String,
                           val start: Long, val end: Long, val status: String)

    companion object {
        private fun ref(row: JSONObject) = Reference(row.getString("storage_kind"), row.getString("id"), row.getLong("version"))

        fun read(role: String, chat: String, now: Long, zone: ZoneId, enabled: Boolean,
                 calendar: Boolean, wander: Boolean, read: (String, String) -> JSONObject?,
                 heads: (String, (JSONObject) -> Boolean) -> Unit, project: (JSONObject) -> JSONObject): RoomMoment {
            val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            var boundary = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val slots = mutableListOf<Appointment>()
            // Read committed heads. Viewing an atmosphere must never reveal a surprise or deliver a due notice.
            if (calendar) for (day in listOf(date.minusDays(1).toString(), date.toString())) {
                val plan = read("private_time_plan", day) ?: continue
                if (plan.optString("owner") != role || plan.optString("parent") != "calendar" ||
                    plan.optString("date") != day || plan.optString("id") != day || plan.optLong("version") <= 0) continue
                val items = plan.optJSONArray("items") ?: continue
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    if (item.optBoolean("surprise") || item.optBoolean("locked") || item.optBoolean("_calendar_remote") ||
                        item.optString("status") !in setOf("planned", "working") ||
                        item.optString("activity") == "wander" && !wander) continue
                    val start = item.getLong("start")
                    val end = item.getLong("end")
                    if (end <= now || end <= start) continue
                    if (start > now) boundary = minOf(boundary, start)
                    else {
                        boundary = minOf(boundary, end)
                        slots += Appointment(day, item.getString("id"), plan.getLong("version"),
                            item.getString("activity"), start, end, item.getString("status"))
                    }
                }
            }
            fun visible(row: JSONObject) = row.optString("owner") == role && !row.optBoolean("withdrawn") &&
                row.optString("source_chat") == chat && row.optString("local_chat") in setOf("", chat) &&
                !row.optString("parent").startsWith("group:") && row.optLong("version") > 0
            if (!enabled) return RoomMoment(role, chat, now, zone, false, null, emptyList(), emptyList(), slots, boundary)
            val rest = read("rest", "current")?.takeIf { visible(it) && it.optString("storage_kind") == "rest" &&
                it.optString("id") == "current" && it.optString("parent") == "private" }?.let {
                val content = it.getJSONObject("content")
                val state = content.optString("state")
                val until = content.optLong("until")
                if (state == "resting" && until > now) boundary = minOf(boundary, until)
                if (state in setOf("resting", "awake")) Rest(ref(it), state,
                    content.optString("mode").takeIf { mode -> state == "resting" && mode in setOf("quiet", "sleep") },
                    SubjectRestPolicy.due(content, now)) else null
            }
            // Only eligible observations count toward each window. Hidden rows and stale
            // references must not displace a still-active observation further down the list.
            fun <T : Any> visibleHeads(kind: String, select: (JSONObject) -> T?): List<T> = buildList {
                heads(kind) { row ->
                    select(row)?.let { add(it) }
                    size < 8
                }
            }
            val feelings = visibleHeads("episode") { row ->
                if (!visible(row) || row.optString("storage_kind") != "episode" || SubjectRestDreams.privateProvenance(row))
                    return@visibleHeads null
                val content = row.getJSONObject("content")
                if (content.optString("status") !in setOf("unresolved", "processing") ||
                    content.optString("attention") == "aside") return@visibleHeads null
                val category = content.getString("category_ref")
                val family = row.optString("category_family", InnerFoundations.find(category)?.family.orEmpty())
                if (family !in setOf("emotion", "feeling", "sentiment")) return@visibleHeads null
                val current = project(row).optJSONObject("time_projection")
                fun intensity(value: JSONObject) = (value.opt("intensity") as? Number)?.toDouble()?.takeIf { it.isFinite() }
                Feeling(ref(row), category, row.getLong("at"), intensity(content), intensity(current ?: content))
            }
            val concerns = visibleHeads("attention_index") { index ->
                if (index.optString("owner") != role || index.optString("parent") == "inactive") return@visibleHeads null
                val kind = index.optString("kind")
                if (kind != "experience" && kind != "direction") return@visibleHeads null
                val id = index.getString("target")
                val row = read(kind, id) ?: return@visibleHeads null
                if (visible(row) && row.optString("storage_kind") == kind && row.optString("id") == id &&
                    row.optString("parent") == "private" && row.optLong("version") == index.optLong("version") &&
                    !SubjectRestDreams.privateProvenance(row)) ref(row) else null
            }
            return RoomMoment(role, chat, now, zone, true, rest, feelings, concerns, slots, boundary)
        }
    }
}
