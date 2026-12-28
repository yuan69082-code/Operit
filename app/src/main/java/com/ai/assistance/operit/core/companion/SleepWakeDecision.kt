package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONObject

private const val SLEEP_QUESTION_TIMEOUT = "到点询问两分钟未得到有效选择，按用户设置醒来"

/** Applies only the due sleep arrangement, never inferred emotions or a new dream. */
internal class SleepWakeDecision(private val context: Context) {
    private val store = CompanionStore(context)
    private fun key(role: String) = "sleep-decision:$role"
    fun remaining(role: String, now: Long): Long =
        SleepWakeDecisionPolicy.remaining(store.read(key(role)).getLong("asked_at"), now)

    fun question(role: String, chat: String, rest: JSONObject, now: Long): String? {
        val version = rest.getInt("version")
        var result: String? = null
        store.update(key(role)) {
            if (it.optInt("rest_version") != version) {
                it.put("rest_version", version).put("phase", "wake").put("asked_at", now).put("chat", chat)
            }
            if (SleepWakeDecisionPolicy.remaining(it.optLong("asked_at"), now) == 0L) result = "expired"
            else result = it.optString("phase", "wake")
        }
        if (result == "expired") {
            apply(role, chat, version, null, SLEEP_QUESTION_TIMEOUT)
            return null
        }
        return result
    }
    fun choose(role: String, chat: String, action: String, minutes: Int?): JSONObject {
        val pending = store.read(key(role))
        check(pending.optString("chat") == chat && pending.optInt("rest_version") > 0) { "当前没有此私聊的到点询问" }
        val version = pending.getInt("rest_version")
        if (action == "request_extension") {
            val rest = SubjectLife(context).rest(role)
            check(rest?.optInt("version") == version && SubjectRestPolicy.due(rest.optJSONObject("content"), System.currentTimeMillis())) { "休息安排已经变化" }
            return store.update(key(role)) { it.put("phase", "duration").put("asked_at", System.currentTimeMillis()) }
                .put("question", "你要延长多久？请用action=extend_sleep和minutes填写分钟数，系统会延长。")
        }
        if (action == "extend_sleep") require(minutes != null && minutes in 1..10080) { "延长时间须为1至10080分钟" }
        return apply(role, chat, version, if (action == "extend_sleep") minutes else null,
            if (action == "extend_sleep") "主体选择延长休息" else "主体同意醒来").also {
                check(it.has("content")) { "休息安排已经变化，旧选择未执行；请读取当前rest记录" }
            }
    }
    fun fromDream(role: String, chat: String, session: String, outcome: String) {
        require(outcome in DreamResponse.awakenings && session.isNotBlank())
        val rest = SubjectLife(context).rest(role) ?: return
        apply(role, chat, rest.getInt("version"), null, outcome, session)
    }

    private fun apply(role: String, chat: String, version: Int, minutes: Int?, reason: String, dreamSession: String? = null): JSONObject {
        val now = System.currentTimeMillis()
        var saved = JSONObject().put("changed", false)
        store.updateSubject(role, "internal-state", "scheduled_sleep_decision") { data ->
            val old = CategoryEvents.row(data, "rest", "current") ?: return@updateSubject
            val content = if (dreamSession != null) {
                val prior = old.getJSONObject("content")
                if (prior.optString("state") != "resting" || prior.optString("session_id") != dreamSession ||
                    old.getInt("version") != version) return@updateSubject
                SubjectRestPolicy.adopt(JSONObject().put("state", "awake"), prior, now, "dream-wake")
                    .put("previous_rest_version", version)
            } else SleepWakeDecisionPolicy.apply(old, version, now, minutes) ?: return@updateSubject
            content.put("device_state_inference", false).put("schedule_decision", reason)
            val frame = InternalStateFrame("scheduled-wake:$version:$now", role, chat, SubjectStateBoundary.revision(data), now, emptySet(), emptyMap(), data.optLong("sequence"))
            saved = JSONObject().put("storage_kind", "rest").put("id", "current").put("parent", "private")
                .put("owner", role).put("source_chat", chat).put("version", version + 1).put("at", now)
                .put("frame_id", frame.id).put("source", "scheduled_sleep_decision").put("content", content)
            CategoryEvents.append(data, frame, saved)
        }
        if (saved.optJSONObject("content")?.optString("state") == "awake") SurpriseEvents.woke(context, role)
        return saved
    }
    fun finish(work: SubjectLife.Work, outcome: String) {
        // A failed attempt keeps its original question deadline. The existing life_run
        // receipt prevents resubmission while question() handles expiry on the next check.
        if (!work.id.startsWith("wake:") || outcome != "completed") return
        val pending = store.read(key(work.role))
        val version = pending.optInt("rest_version")
        val phase = pending.optString("phase")
        if (pending.optString("chat") != work.chat || !work.id.endsWith(":$version:$phase")) return
        // The runtime also returns normally when the original two-minute window runs out.
        val reason = when {
            SleepWakeDecisionPolicy.remaining(pending.getLong("asked_at"), System.currentTimeMillis()) == 0L -> SLEEP_QUESTION_TIMEOUT
            phase == "wake" -> "到点询问未选择延长，按用户设置醒来"
            else -> return
        }
        apply(work.role, work.chat, version, null, reason)
    }
}

internal object SleepWakeDecisionPolicy {
    fun remaining(askedAt: Long, now: Long): Long = (120_000L - (now - askedAt)).coerceIn(0L, 120_000L)

    fun apply(rest: JSONObject, expected: Int, now: Long, minutes: Int?): JSONObject? {
        if (rest.optInt("version") != expected || !SubjectRestPolicy.due(rest.optJSONObject("content"), now)) return null
        val prior = rest.getJSONObject("content")
        if (minutes != null) {
            require(minutes in 1..10080)
            return JSONObject(prior.toString()).put("until", now + minutes * 60_000L)
        }
        return SubjectRestPolicy.adopt(JSONObject().put("state", "awake"), prior, now, "scheduled-wake")
            .put("previous_rest_version", expected)
    }
}
