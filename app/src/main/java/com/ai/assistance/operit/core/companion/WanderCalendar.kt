package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONObject

/** One tap and companion_life free_plan use the same versioned calendar write. */
internal class WanderCalendar(private val context: Context) {
    fun schedule(role: String, date: String, immediate: Boolean = false, minutes: Int? = null): JSONObject {
        val time = PrivateTime(context)
        val plan = time.status(role, date, false).optJSONObject("plan")
        val request = JSONObject().put("date", date).put("expected_version", plan?.getInt("version") ?: 0)
            .put("wander", if (immediate) "now" else "random")
        if (minutes != null) request.put("minutes", minutes)
        val saved = time.savePlan(role, request, manual = AssistantScope.callerId() == null)
        val item = saved.getJSONArray("items").objects().single { it.getString("id") == saved.getString("wander_slot_id") }
        return JSONObject(item.toString()).put("date", date).put("version", saved.getInt("version"))
    }

    companion object {
        fun requireScheduling(options: WanderOptions, assistant: Boolean) {
            require(options.enabled) { "请先开启无目的漫游" }
            require(!assistant || options.selfSchedule) { "园园未开启主体自行安排漫游" }
        }

        fun checkLength(options: WanderOptions, duration: Long, previous: Long?, assistant: Boolean) {
            require(duration in WanderCalendarPolicy.MINUTE..1440 * WanderCalendarPolicy.MINUTE) { "漫游时长应为 1 到 1440 分钟" }
            require(!assistant || previous == null || duration <= previous || options.allowExtend) { "园园未允许主体自行延长漫游" }
        }
    }
}
