package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

/** One durable appointment per assistant, consumed only by the existing dispatcher. */
internal class ReplyPrediction(private val context: Context) {
    private val store = CompanionStore(context)
    private fun key(role: String) = "reply-prediction:$role"
    fun status(role: String) = store.read(key(role))
    fun anyEnabled() = store.preferences.getStringSet("prediction_roles", emptySet()).orEmpty().any { status(it).optBoolean("enabled") }
    suspend fun configure(role: String, enabled: Boolean, windows: String): JSONObject {
        if (enabled) ReplyPredictionPolicy.validate(windows)
        if (enabled) com.ai.assistance.operit.data.preferences.CharacterCardManager.getInstance(context)
            .setToolSelected(role, "builtin", "companion_schedule", true)
        synchronized(ReplyPrediction::class.java) {
            val roles = store.preferences.getStringSet("prediction_roles", emptySet()).orEmpty().toSet() + role
            check(store.preferences.edit().putStringSet("prediction_roles", roles).commit())
        }
        val saved = store.update(key(role)) {
            it.put("enabled", enabled).put("windows", windows).put("at", 0L)
                .put("ticket", UUID.randomUUID().toString()).put("status", if (enabled) "waiting_for_turn" else "disabled")
        }
        CompanionRuntime.predictionSettingsChanged(role)
        com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context)
        return saved
    }
    fun invalidate(role: String) {
        if (!status(role).optBoolean("enabled")) return
        store.update(key(role)) {
        it.put("at", 0L).put("ticket", UUID.randomUUID().toString()).put("status", "user_replied")
        }
    }
    fun begin(role: String, chat: String): JSONObject = store.update(key(role)) {
        if (it.optBoolean("enabled")) {
            it.put("ticket", UUID.randomUUID().toString()).put("at", 0L).put("chat", chat).put("status", "awaiting_prediction")
        }
    }
    /** Read enablement and the ticket from the same persisted snapshot. Disabling
     * prediction must omit its requirement, not just suppress the resulting timer. */
    fun requestControl(role: String, chat: String, recordSnapshot: Boolean, wakeTicket: String? = null): JSONObject? {
        val before = status(role)
        if (!before.optBoolean("enabled")) return null
        // next() already claimed this wake. Replacing its ticket here loses the
        // identity needed to finish it safely if generation times out.
        if (wakeTicket != null && (before.optString("ticket") != wakeTicket || before.optString("chat") != chat)) return null
        val setting = if (recordSnapshot && wakeTicket == null) begin(role, chat) else before
        if (!setting.optBoolean("enabled")) return null
        return JSONObject().put("ticket", setting.optString("ticket"))
            .put("windows", setting.optString("windows")).put("max_minutes", 30)
    }
    fun predict(role: String, chat: String, ticket: String, minutes: Int, purpose: String): JSONObject {
        var accepted = false
        val saved = store.update(key(role)) {
            // A user can turn prediction off while a normal/calendar turn is still
            // finishing. Its late tool result is obsolete, not a failed calendar action.
            if (!it.optBoolean("enabled")) return@update
            require(minutes in 1..30) { "预测间隔须为1至30分钟" }
            require(purpose.isNotBlank() && purpose.length <= 500) { "请简短说明预测依据" }
            check(it.optString("ticket") == ticket && it.optString("chat") == chat) { "预测已过期，请使用本轮prediction.ticket" }
            it.put("at", System.currentTimeMillis() + minutes * 60_000L).put("purpose", purpose).put("status", "scheduled")
            accepted = true
        }
        return JSONObject(saved.toString()).put("prediction_accepted", accepted)
            .put("message", if (accepted) "本轮预测已保存" else "用户已关闭预测，本次结果作废；其他日程和本轮回复继续，无需重试预测。")
    }
    fun next(role: String, chat: String, now: Long): SubjectLife.Work? {
        val before = status(role)
        if (!before.optBoolean("enabled") || before.optLong("at") !in 1..now || before.optString("chat") != chat ||
            !ReplyPredictionPolicy.allowed(before.optString("windows"), now)) return null
        if (PrivateTime(context).occupied(role, now)) return null
        var work: SubjectLife.Work? = null
        store.update(key(role)) {
            if (it.optBoolean("enabled") && it.optLong("at") in 1..now && it.optString("chat") == chat &&
                ReplyPredictionPolicy.allowed(it.optString("windows"), now)) {
                val ticket = UUID.randomUUID().toString()
                it.put("at", 0L).put("ticket", ticket).put("status", "awaiting_prediction")
                work = SubjectLife.Work(role, chat, "prediction:$ticket",
                    "预测的回复等待时间已到，尚未收到用户新消息。可以只查看并保持安静，不必联系用户。请在本轮最终operit_state_report的reply_prediction里填写下一次1至30分钟的预测。上次依据：${it.optString("purpose")}")
            }
        }
        return work
    }
    fun valid(role: String, id: String): Boolean = status(role).let { it.optBoolean("enabled") && id == "prediction:${it.optString("ticket")}" }
    fun complete(role: String, chat: String, ticket: String?, report: JSONObject?): String? {
        if (ticket == null) return null
        val setting = status(role)
        if (!setting.optBoolean("enabled") || setting.optString("chat") != chat || setting.optString("ticket") != ticket) return null
        if (report?.has("reply_prediction") == true) {
            val choice = report.getJSONObject("reply_prediction")
            val minutes = choice.getDouble("minutes")
            require(minutes.isFinite() && minutes == minutes.toInt().toDouble()) { "reply_prediction.minutes须为整数" }
            predict(role, chat, choice.getString("request_id"), minutes.toInt(), choice.getString("purpose"))
        }
        // Interrupted tool/stream processing never delivered a final report to check.
        val finished = finish(role, ticket, interrupted = report == null)
        return if (finished && report != null) "本轮模型没有填写下一次预测，未安排自动查看。" else null
    }
    fun finish(role: String, ticket: String, interrupted: Boolean): Boolean {
        if (status(role).optString("status") != "awaiting_prediction") return false
        var finished = false
        store.update(key(role)) {
            if (it.optBoolean("enabled") && it.optString("status") == "awaiting_prediction" && it.optString("ticket") == ticket) {
                it.put("status", if (interrupted) "prediction_interrupted" else "missing_prediction")
                finished = true
            }
        }
        return finished
    }
    companion object {
        const val instructions = "预测回复唤醒已由用户开启：每轮回复和每次自主唤醒结束前，在原有最终<operit_state_report> JSON里附加reply_prediction:{request_id:本轮prediction.ticket,minutes:1至30的整数,purpose:简短预测依据}，与原报告一次提交，宿主会保存预约，不需要额外调用模型。它表示预计用户多久回复或多久后再查看，不是必须主动发消息。安静查看也必须填写下一次；若已用companion_schedule action=predict保存则不用重复填写。用户新消息撤销旧预测；白名单外、睡眠中和已有活动占用时不执行预测唤醒，等待允许时段，不抢占原活动。此预测与action=set的主动联系计划不同。"
    }
}

internal object ReplyPredictionPolicy {
    // Empty means all day. Multiple windows use commas; midnight wrapping is supported.
    private fun ranges(value: String) = if (value.isBlank()) emptyList() else value.split(',').map {
        val parts = it.trim().split('-')
        require(parts.size == 2) { "时间格式：09:00-20:00，多段用英文逗号分隔" }
        LocalTime.parse(parts[0].trim()) to LocalTime.parse(parts[1].trim())
    }
    fun validate(value: String) { ranges(value) }
    fun allowed(value: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val time = Instant.ofEpochMilli(now).atZone(zone).toLocalTime()
        val windows = ranges(value)
        return windows.isEmpty() || windows.any { (start, end) ->
            if (start == end) true else if (start < end) time >= start && time < end else time >= start || time < end
        }
    }
}
