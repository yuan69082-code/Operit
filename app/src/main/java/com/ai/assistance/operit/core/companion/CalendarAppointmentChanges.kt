package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Shared UI/tool entry: a repeating occurrence never silently changes its series. */
internal class CalendarAppointmentChanges(private val context: Context) {
    fun edit(role: String, a: JSONObject): JSONObject = synchronized(PrivateTime::class.java) {
        require(!a.has("surprise")) { "改时间不能修改日程的可见范围，请用 free_plan 新建惊喜" }
        val time = PrivateTime(context)
        val date = a.getString("date")
        val id = a.getString("slot_id")
        val plan = requireNotNull(time.status(role, date, false).optJSONObject("plan")) { "当天没有安排" }
        require(plan.getInt("version") == a.getInt("expected_version")) { "安排已变化，请先free_status读取" }
        val item = plan.getJSONArray("items").objects().firstOrNull { it.getString("id") == id }
            ?: error("安排不存在")
        require(com.ai.assistance.operit.data.preferences.AssistantScope.callerId() != null || PrivateTimePolicy.userMayEdit(item)) {
            "助手安排的内容请划线留言，由助手决定如何修改"
        }
        val now = System.currentTimeMillis()
        val running = PrivateTimePolicy.runningWander(item, now)
        require(running || PrivateTimePolicy.editableAppointment(item, now)) { "只能修改尚未开始的安排或进行中的漫游" }
        val source = item.optString("reservation_source")
        val repeated = source.startsWith("repeat:")
        val scope = a.optString("scope")
        if (repeated && scope.isBlank()) return@synchronized JSONObject()
            .put("status", "scope_required").put("saved", false)
            .put("question", "这是重复安排：仅修改当前这次，还是当前及后续重复安排？请明确选择后重新提交。")
            .put("choices", JSONArray(listOf("occurrence", "following")))
        require(scope in setOf("", "occurrence", "following") && (repeated || scope != "following")) { "scope须为occurrence或following" }
        val start = a.getLong("start")
        val end = a.getLong("end")
        if (running) {
            require(scope != "following" && start == item.getLong("start")) { "漫游开始后只能调整当次结束时间或停止" }
            return@synchronized time.moveAppointment(role, date, id, a.getInt("expected_version"), start, end)
        }
        val zone = ZoneId.of(requireNotNull(time.config(role)).getString("zone"))
        val target = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        require(start > System.currentTimeMillis() && end > start && end <= target.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()) {
            "请选择未来的时间，结束须晚于开始且在同一天内"
        }
        if (scope == "following") {
            val repeats = CalendarRepeats(context)
            val state = repeats.read(role)
            val rule = state.getJSONArray("rules").objects().firstOrNull {
                source == "repeat:${it.getString("id")}:${it.getInt("revision")}"
            } ?: error("重复规则已经变化，请刷新安排")
            val originalDate = LocalDate.parse(item.optString("repeat_date", date))
            val shift = ChronoUnit.DAYS.between(originalDate, target)
            rule.put("anchor", if (shift == 0L) rule.optString("anchor", rule.getString("from")) else target.toString())
            rule.put("from", target.toString())
                .put("start", Instant.ofEpochMilli(start).atZone(zone).toLocalTime().toString())
                .put("end", Instant.ofEpochMilli(end).atZone(zone).toLocalTime().toString())
            require(rule.getString("end") != "00:00") { "重复安排的结束时间请选在当天午夜之前" }
            if (rule.optString("until").isNotBlank()) rule.put("until", LocalDate.parse(rule.getString("until")).plusDays(shift).toString())
            if (rule.getString("frequency") == "weekly") rule.put("days", JSONArray(rule.getJSONArray("days").let { days ->
                (0 until days.length()).map { Math.floorMod(days.getInt(it) - 1L + shift, 7L).toInt() + 1 }
            }))
            if (rule.getString("frequency") == "dates") rule.put("dates", JSONArray(rule.getJSONArray("dates").let { dates ->
                (0 until dates.length()).map { LocalDate.parse(dates.getString(it)) }.filter { it >= originalDate }
                    .map { it.plusDays(shift).toString() }
            }))
            return@synchronized repeats.save(role, state.getInt("version"), rule).put("scope", "following")
        }
        time.moveAppointment(role, date, id, a.getInt("expected_version"), start, end)
    }

    companion object {
        const val instructions = "free_repeat_status读取重复规则及version；free_repeat_save用details:{expected_version,rule:{id:修改时填,from:YYYY-MM-DD,until:可空,start:HH:mm,end:HH:mm,zone:时区,activity:漫游填wander或普通事项省略,frequency:daily|weekly|interval|monthly|yearly|dates,every:间隔天数,days:[1至7的星期],dates:[YYYY-MM-DD],message:安排内容}}。monthly/yearly以from为基准，月底不足取当月末日，闰日取2月末日；下一次仍按原基准。dates仅在列出的具体日期执行。free_repeat_delete用details:{expected_version,id}删除后续规则。助手安排保存为助手意图，不冒充用户留言。free_edit用details:{date:原日期,slot_id,expected_version:原日计划版本,start:新开始毫秒,end:新结束毫秒,scope:occurrence|following}改期或改时间。重复项未选scope时系统返回scope_required且不会保存，须明确选择仅当次或当次及后续；替用户修改且未说明范围时先问用户，自主安排由你明确决定范围。进行中的漫游保留start，仅调整当次end或取消。已执行历史不改写。"
    }
}
