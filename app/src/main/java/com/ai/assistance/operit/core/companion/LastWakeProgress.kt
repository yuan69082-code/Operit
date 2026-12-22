package com.ai.assistance.operit.core.companion

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.json.JSONObject

/** Read on IO before dispatching new work. A wake finishing and its goal being met are separate facts. */
internal object LastWakeProgress {
    private const val NO_RECORD = "这个私聊窗口没有可核实的上次唤醒记录，进度未知。"
    private val clock = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun describe(context: Context, role: String, chat: String, exitAt: Long): String {
        if (role.isBlank() || chat.isBlank() || AssistantWindowRouter.chat(context, role) != chat ||
            InternalStateStore(context).recipientScope(role, chat)) return NO_RECORD
        val store = CompanionStore(context)
        fun matches(row: JSONObject) = row.optString("owner") == role && row.optString("source_chat") == chat &&
            row.optLong("at") in 1L..exitAt

        // runtime_run is newest first. Diagnostics and recovery notices are not previous work.
        var offset = 0
        var run: JSONObject? = null
        while (run == null) {
            val rows = store.activityPage(role, "runtime_run", "private", offset)
            run = rows.take(8).firstOrNull { matches(it) && it.optString("source") !in setOf("", AppRestart.SOURCE) }
            if (rows.size <= 8) break
            offset += 8
        }
        val last = run ?: return NO_RECORD
        val id = last.getString("activity")
        val source = last.getString("source").take(60)
        val at = Instant.ofEpochMilli(last.getLong("at")).atZone(ZoneId.systemDefault()).format(clock)
        val steps = last.optJSONArray("steps").objects().filter { it.optLong("at") <= exitAt }
        // Journal recovery can already have marked a previously running turn interrupted.
        val status = if (last.optLong("updated_at") <= exitAt) last.optString("status")
            else steps.lastOrNull()?.optString("status")
        val outcome = when (status) {
            "completed" -> "本轮已收尾"
            "skipped" -> "本轮未正常完成"
            "deferred" -> "本轮已暂存"
            "interrupted" -> "本轮中断"
            else -> "退出时本轮未确认收尾"
        }
        val header = "上次唤醒时间 $at，来源为$source，$outcome。"
        val activity = store.activityRead(role, "activity", id)?.takeIf(::matches)
        val trigger = activity?.optString("trigger").orEmpty().removePrefix("wake:")
        // Dreams have a separate recall and disclosure policy. Do not quote any scene or note.
        if ("梦" in source || trigger.startsWith("wake-dream:") || trigger.startsWith("wake:")) return header
        val life = store.activityRead(role, "life_activity", id)?.takeIf(::matches)
        val slot = PrivateTime(context).slot(role, trigger)?.let { (date, item) ->
            val plan = store.activityRead(role, "private_time_plan", date) ?: return@let null
            item.takeIf { plan.optLong("updated_at") <= exitAt }
        }
        val summary = life?.let { row ->
            ActivityCheckpoint.summary(row) { actionId ->
                store.activityRead(role, "action", actionId)?.takeIf {
                    matches(it) && it.optLong("finished_at") <= exitAt && it.optString("activity_id") == id
                }
            }
        }
        return buildString {
            append(header)
            // Quote only goal/progress fields, never raw requests, tool results, notifications or errors.
            val goal = when {
                slot != null -> slot.optString("goal")
                trigger.startsWith("schedule:") || trigger.startsWith("explore:") ->
                    activity?.optString("source").orEmpty().substringBefore('\n')
                else -> ""
            }
            if (goal.isNotBlank()) append(" 当时的目标「${goal.take(100)}」。")
            when (slot?.optString("status")) {
                "completed" -> append(" 时间表已保存为完成。")
                "working" -> append(" 时间表仍记为进行中。")
                "paused" -> append(" 时间表已记为暂停。")
                "cancelled" -> append(" 时间表已取消。")
            }
            val progress = listOfNotNull(slot?.optString("progress"),
                life?.takeIf { it.optLong("progress_at") <= exitAt }?.optString("progress_note"),
                life?.takeIf { it.optLong("choice_at") <= exitAt }?.optString("progress"))
                .filter { it.isNotBlank() }.distinct().take(2)
            for (note in progress) append(" 已记进度「${note.take(120)}」。")
            steps.lastOrNull { it.optString("status") == "running" }?.let {
                append(" 最后记录到${it.optString("detail").take(80)}。")
            }
            val receipts = summary?.optJSONArray("recent_receipts").objects()
            if (receipts.isNotEmpty()) append(receipts.joinToString("、", " 最近操作回执为", "。") {
                val result = when (it.optString("status")) {
                    "completed" -> "成功"
                    "denied" -> "未执行"
                    "failed" -> "失败"
                    "partial" -> "部分完成"
                    else -> "结果未确认"
                }
                it.optString("tool") + result
            })
            if (life != null) append(" 原活动 ID 为${id.take(100)}。")
            append(" 请核对原回执，已完成或结果不明的操作不可重放。")
        }
    }
}
