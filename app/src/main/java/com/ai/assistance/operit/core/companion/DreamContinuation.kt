package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** Retry receipts belong to one sleep, never to the next night's queue. */
internal object DreamContinuation {
    const val RETRY_DELAY = 180_000L
    const val MAX_RETRIES = 2
    fun hasRetry(process: JSONObject) =
        process.optInt("retry_count") < MAX_RETRIES && process.optLong("next_retry_at") > 0
    val paused = setOf("failed", "interrupted", "refused", "invalid_response")

    fun sameSleep(process: JSONObject, rest: JSONObject?): Boolean = !process.optBoolean("replica_only") && rest != null &&
        rest.optString("state") == "resting" && rest.optString("session_id").isNotBlank() &&
        process.optString("rest_session") == rest.optString("session_id")

    fun canResume(process: JSONObject, rest: JSONObject?, now: Long): Boolean =
        process.optString("status") in paused && sameSleep(process, rest) && !SubjectRestPolicy.due(rest, now)

    fun retryDue(process: JSONObject, rest: JSONObject?, now: Long): Boolean =
        canResume(process, rest, now) && hasRetry(process) && process.getLong("next_retry_at") <= now

    /** A ticket owns a cursor even before the first draw. No material or preset is consumed here. */
    fun initial(run: JSONObject, rest: JSONObject) = JSONObject()
        .put("id", run.getString("id")).put("owner", run.getString("owner")).put("source_chat", run.getString("source_chat"))
        .put("at", run.getLong("at")).put("plan", JSONObject(run.getString("text"))).put("rest_version", rest.getInt("version"))
        .put("design_version", 5).put("rest_session", rest.getJSONObject("content").getString("session_id"))
        .put("reality", "DREAM_NOT_REALITY").put("status", "resume_claimed").put("next_step", 0).put("parent", "pending")

    fun recreated(process: JSONObject, sleep: JSONObject?, now: Long) = process.apply {
        put("status", "interrupted").put("interruption", "process_recreated")
            .put("end_reason", "process_recreated").put("stopped_at", now)
        if (optInt("retry_count") < MAX_RETRIES && canResume(this, sleep, now))
            put("next_retry_at", now + RETRY_DELAY)
        else remove("next_retry_at")
    }

    fun markClaimed(process: JSONObject, now: Long) {
        val counter = if (process.optString("status") == "resume_authorized") "manual_resume_count" else "retry_count"
        process.put(counter, process.optInt(counter) + 1).put("retry_started_at", now)
            .put("status", "resume_claimed").put("parent", "pending")
        process.remove("next_retry_at")
    }

    fun resumed(process: JSONObject) = process.has("retry_started_at") ||
        process.optInt("manual_resume_count") > 0 || process.optInt("retry_count") > 0

    fun outcome(process: JSONObject): String {
        val reason = reasonLabel(process.optString("end_reason"))
        if (process.optString("status") != "completed") return "本场梦保存了进度，停止原因：$reason。"
        val result = if (resumed(process)) "本场梦已续梦成功并结束" else "本场梦已结束"
        return "$result（$reason）。回忆可能只浮现片段，不代表做梦失败。"
    }

    fun reasonLabel(reason: String): String = when (reason) {
        "planned_turns_reached", "drawn_rhythm_reached", "planned_steps_reached" -> "已完成计划次数"
        "startled_awake" -> "惊醒"
        "struggled_awake" -> "挣扎醒"
        "subject_ended" -> "主体主动结束整个梦"
        "environment_ended" -> "旧版场景模型结束了梦"
        "sleep_time_reached" -> "本次睡眠已到安排时间"
        "sleep_ended" -> "主体已醒来"
        "sleep_replaced" -> "已进入另一次休息，旧梦不再续接"
        "wake_interrupt" -> "收到本次休息允许的打扰或唤醒请求"
        "model_error" -> "模型调用或梦境处理报错"
        "invalid_response" -> "模型返回格式不符合梦境要求"
        "model_unavailable" -> "模型未生成本步梦境内容"
        "process_recreated" -> "应用进程中断，已恢复断点"
        "interrupted" -> "运行被中断，已有片段保留"
        "user_ended" -> "已手动结束续梦"
        "not_completed", "" -> "旧记录未保存具体停止原因"
        else -> reason
    }
}
