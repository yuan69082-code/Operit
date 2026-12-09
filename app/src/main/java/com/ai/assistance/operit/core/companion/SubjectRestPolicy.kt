package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** A chosen arrangement, not a biological sleep model or an idle scheduler. */
internal object SubjectRestPolicy {
    private val wakeSources = setOf("user_message", "study", "phone", "software", "task", "notification")
    private fun invalid(path: String, rule: String, hint: String): Nothing =
        throw InternalStateReportIssue("rest_dream", path, rule, hint)

    fun adopt(change: JSONObject, prior: JSONObject?, now: Long, frame: String): JSONObject {
        val state = change.getString("state")
        val result = JSONObject().put("state", state)
        if (state == "awake") {
            if (prior != null) result.put("previous_rest", prior.optString("session_id"))
                .put("actual_end", now).put("previous_expected_end", prior.opt("until"))
            prior?.optString("consolidation")?.takeIf { it.isNotBlank() }?.let { result.put("awake_consolidation", it) }
            return result
        }
        val mode = change.optString("mode", "quiet") // Published resting means quiet rest, not an invented bedtime.
        if (mode !in setOf("quiet", "sleep")) invalid("rest.mode", "ENUM_VALUE", "休息模式只可填quiet或sleep。")
        val until = if (change.has("until")) change.getLong("until") else 0L
        val wake = if (!change.has("wake_sources")) JSONArray() else change.optJSONArray("wake_sources")
            ?: invalid("rest.wake_sources", "EXPECTED_ARRAY", "wake_sources须为唤醒来源数组，可选${wakeSources.joinToString("/")}。")
        // Name the failing field so the existing same-turn repair can correct the
        // arrangement. A generic rest_dream error stranded otherwise valid sleep.
        for (index in 0 until wake.length()) {
            if (wake.opt(index) !is String || wake.getString(index) !in wakeSources)
                invalid("rest.wake_sources[$index]", "ENUM_VALUE",
                    "wake_sources只接受${wakeSources.joinToString("/")}。schedule不是唤醒来源；定时醒来填写rest.until，自身预约是否延后使用defer_internal。保留原入睡意图、时间和梦境计划，只修正此来源字段。")
        }
        if (wake.length() > 16) invalid("rest.wake_sources", "ENUM_VALUE", "唤醒来源最多16项，只填写实际选择的来源。")
        if (until != 0L && until <= now) invalid("rest.until", "ENUM_VALUE", "结束时间已过去；根据当前时间重新选择未来的毫秒时间，不原样重交旧时间。")
        if (mode == "sleep" && until <= now && wake.length() == 0)
            invalid("rest.until", "ENUM_VALUE", "睡眠须有未来的until结束时间或明确的wake_sources唤醒条件。")
        val interruption = change.optString("interruption", if (wake.length() > 0) "judge" else "buffer")
        if (interruption !in setOf("buffer", "judge", "wake"))
            invalid("rest.interruption", "ENUM_VALUE", "interruption只可填buffer、judge或wake。")
        require(mode != "sleep" || until > now || interruption != "buffer") {
            "rest: sleep without a time must admit its chosen wake condition; use quiet for open-ended rest"
        }
        val sameSession = prior?.optString("state") == "resting"
        result.put("mode", mode).put("session_id", if (sameSession) prior!!.optString("session_id", frame) else frame)
            .put("started_at", if (sameSession) prior!!.optLong("started_at", now) else now)
            .put("until", if (until > 0) until else JSONObject.NULL)
            .put("wake_sources", wake).put("interruption", interruption)
            .put("defer_internal", change.optBoolean("defer_internal", true))
        change.optJSONObject("dream_plan")?.let { plan ->
            require(plan.keys().asSequence().all { it in setOf("steps", "theme", "tone", "form", "recall", "theme_mode", "theme_count") })
            if (plan.has("steps")) require(SubjectContracts.integer(plan, "steps") in 1..Int.MAX_VALUE / 2) { "rest.dream_plan.steps须为正整数；旧字段仅兼容保存，新梦次数由用户预设或系统随机决定" }
            if (plan.has("theme_mode")) require(plan.get("theme_mode") in setOf("single", "multiple", "random")) { "dream_plan.theme_mode: single|multiple|random" }
            if (plan.has("theme_count")) {
                val count = SubjectContracts.integer(plan, "theme_count")
                require(count in 2..DreamDesign.themes.size && plan.optString("theme_mode") == "multiple") { "dream_plan.theme_count仅用于multiple，范围2..${DreamDesign.themes.size}" }
            }
            for (key in listOf("theme", "tone", "form", "recall")) if (plan.has(key)) {
                require(plan.get(key) is String && plan.getString(key).length <= 1000) { "rest.dream_plan.$key" }
            }
            result.put("dream_plan", JSONObject(plan.toString()))
        }
        change.optString("consolidation").takeIf { it.isNotBlank() }?.let {
            require(it.length <= 2000)
            result.put("consolidation", it)
        }
        return result
    }

    fun due(rest: JSONObject?, now: Long): Boolean = rest?.optString("state") == "resting" &&
        rest.optLong("until") > 0 && now >= rest.optLong("until")

    fun admission(rest: JSONObject?, source: String, now: Long): String {
        if (rest == null || rest.optString("state") != "resting" || due(rest, now)) return "process"
        val matches = rest.optJSONArray("wake_sources")?.let { list ->
            (0 until list.length()).any { list.optString(it) == source }
        } == true
        return if (matches) rest.optString("interruption", "buffer") else "buffer"
    }

    fun label(rest: JSONObject?, busy: String?, now: Long): String = when {
        !busy.isNullOrBlank() -> "忙 · $busy"
        due(rest, now) -> "休息时段已结束，等待续接"
        rest?.optString("state") == "resting" && rest.optString("mode") == "sleep" -> "睡眠中"
        rest?.optString("state") == "resting" -> "安静休息中"
        else -> "空闲"
    }
}
