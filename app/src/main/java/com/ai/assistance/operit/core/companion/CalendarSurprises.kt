package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONObject
import java.util.UUID

/** Only the opaque slot participates in plan history, search, calendar sync and the shared plan cache.
 * The caller supplies the audience from the host, never from the tool's JSON. */
internal object CalendarSurprises {
    const val PLACEHOLDER = "🔒 惊喜安排，到点揭晓"
    const val INSTRUCTIONS = "惊喜用 free_plan 的 items:[{surprise:true,start:毫秒,end:毫秒,activity:\"other\",goal:惊喜正文}]，仅一次、未来、同日，系统生成 id。可用 action=form、operation=free_plan、details={date,surprise:true} 取表。不带重复、漫游、检查点或整理范围。对方只见时段、安排者和锁。用 free_status 查看自己准备的内容，别提前写进回复、随记或公开记录。开始前只有安排者可用 free_edit 改时间、free_edit_content 改正文、free_progress 传 status=cancelled 和 note=已取消 来取消。到点按正常安排处理。"

    fun locked(item: JSONObject) = item.optBoolean("surprise") && item.optBoolean("locked")

    fun booking(input: JSONObject, manual: Boolean, now: Long): JSONObject {
        require(input.opt("surprise") == true) { "惊喜安排请填 surprise=true，普通安排省略此字段" }
        val allowed = setOf("surprise", "start", "end", "activity", "goal")
        require(input.optString("activity") == "other" && input.keys().asSequence().all { it in allowed }) {
            "惊喜仅支持单次普通安排，只填 surprise、start、end、activity=other、goal。编号由系统生成"
        }
        val start = input.getLong("start")
        require(start > now) { "惊喜须选择未来的开始时间" }
        // Generate the identifier too. A model-chosen title or slug would disclose the surprise.
        return JSONObject().put("id", "s-" + UUID.randomUUID()).put("start", start).put("end", input.getLong("end"))
            .put("activity", "other").put("goal", PLACEHOLDER).apply { if (manual) put("message", PLACEHOLDER) }
    }

    fun requireAuthor(item: JSONObject, actor: String, now: Long) {
        require(locked(item) && item.optString("author") == actor) { "惊喜只能由安排者在揭晓前修改或取消" }
        require(PrivateTimePolicy.editableAppointment(item, now)) { "这条惊喜已开始或已取消" }
    }

    /** Preserve only an independent copy in the author's view. Never return that view to a writer. */
    fun visiblePlan(store: CompanionStore, role: String, snapshot: JSONObject, viewer: String?, now: Long): JSONObject {
        fun eligible(item: JSONObject) = locked(item) && item.optString("status") == "planned" &&
            (item.getLong("start") <= now || item.optString("author") == viewer)
        if (snapshot.getJSONArray("items").objects().none(::eligible)) return snapshot
        if (viewer == "assistant") check(AssistantScope.callerId() == role) { "仅当前助手可查看自己的惊喜" }
        val date = snapshot.getString("date")
        return store.activityTransaction(role) { archive ->
            // Re-read under the write lock. A cancellation or move may have won since the cache read.
            val plan = requireNotNull(archive.categoryRow("private_time_plan", date))
            val previews = mutableMapOf<String, String?>()
            var revealed = false
            for (item in plan.getJSONArray("items").objects().filter(::eligible)) {
                // The reservation and sealed body can arrive in either order. Never release a placeholder.
                val text = archive.calendarSecret(item, now)
                if (text != null && item.getLong("start") <= now) {
                    archive.removeCalendarSecret(item)
                    setText(item, text)
                    item.put("locked", false)
                    revealed = true
                } else if (viewer != null) previews[item.getString("id")] = text
            }
            val saved = if (revealed) archive.activityWrite("private_time_plan", date, "calendar") {
                plan.put("updated_at", now)
            } else plan
            if (previews.isEmpty()) saved else JSONObject(saved.toString()).apply {
                for (item in getJSONArray("items").objects()) {
                    val id = item.getString("id")
                    if (id !in previews) continue
                    val text = previews[id]
                    if (text != null) setText(item, text)
                    else item.put("_calendar_remote", true)
                }
            }
        }
    }

    private fun setText(item: JSONObject, text: String) {
        item.put("goal", text)
        if (item.optString("author") == "user") item.put("message", text)
    }

    fun reschedule(archive: InternalStateArchive, old: JSONObject, moved: JSONObject) {
        val body = requireNotNull(archive.calendarSecret(old)) { "惊喜内容尚未同步，请稍后再改时间" }
        archive.removeCalendarSecret(old)
        archive.saveCalendarSecret(moved, body)
    }

    fun cancel(archive: InternalStateArchive, item: JSONObject) {
        archive.removeCalendarSecret(item)
        setText(item, "已取消的惊喜")
    }
}
