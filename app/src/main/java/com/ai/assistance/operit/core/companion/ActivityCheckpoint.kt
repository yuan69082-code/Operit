package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** The life_activity row owns progress. Only the action archive can prove an effect. */
internal object ActivityCheckpoint {
    val fields = setOf("motivation", "progress", "obstacle", "next_step")
    val choices = setOf("checkpoint", "pause", "continue", "end")

    fun requireWindow(row: JSONObject, role: String, chat: String) {
        require(row.getString("owner") == role && row.getString("source_chat") == chat) { "活动只能在原助手的原窗口续接" }
    }

    fun transition(row: JSONObject, phase: String, toolsUsed: Int?, interruption: String?, now: Long): JSONObject {
        require(phase in setOf("executing", "paused", "completed"))
        val previous = row.optString("phase")
        val launch = phase == "executing" && toolsUsed == null
        if (launch) {
            check(previous !in setOf("ended", "completed", "paused")) { "活动已停止，不能直接重放" }
            if (previous == "ready") row.put("resumed_at", now).put("resume_count", row.optInt("resume_count") + 1)
        }
        // A budget update or the last response after an explicit pause/continue/end
        // must not undo the decision or consume another dispatch.
        val target = if (!launch && previous in setOf("ready", "ended", "paused", "completed")) previous else phase
        if (toolsUsed != null) row.put("tools_used", maxOf(row.optInt("tools_used"), toolsUsed))
        if (interruption != null && phase == "paused") {
            row.put("last_interruption", interruption).put("interrupted_at", now)
        }
        return row.put("phase", target).put("parent", if (target == "paused") "pending" else target)
    }

    fun decide(row: JSONObject, choice: String, note: String, details: JSONObject, now: Long): JSONObject {
        require(choice in choices && note.isNotBlank())
        val phase = row.getString("phase")
        check(phase !in setOf("ended", "completed")) { "活动已经结束" }
        // Self-reported progress is intentionally separate from the host's receipt index.
        for (field in fields) if (details.has(field)) {
            val text = details.get(field)
            require(text is String && text.length <= 600) { "$field 需要600字以内文字" }
            row.put(field, text)
        }
        if (choice == "checkpoint") {
            check(phase == "executing") { "只在执行中的活动记录进度" }
            return row.put("progress_note", note).put("progress_at", now)
        }
        val next = when (choice) {
            "continue" -> "ready"
            "pause" -> "paused"
            else -> "ended"
        }
        return row.put("choice", choice).put("choice_note", note).put("choice_at", now)
            .put("phase", next).put("parent", if (next == "paused") "pending" else next)
    }

    /** Parameter order and the model's explanation can change across request frames.
     * Keep argument values exact, including the order of repeated names. */
    fun requestKey(request: JSONObject): JSONObject {
        val params = request.getJSONArray("parameters")
        val ordered = (0 until params.length()).map { params.getJSONObject(it) }.sortedBy { it.getString("name") }
        return JSONObject().put("tool", request.getString("tool")).put("parameters", JSONArray(ordered))
    }

    fun bind(row: JSONObject, key: String, id: String) {
        val index = row.optJSONArray("operation_refs") ?: JSONArray()
        row.put("operation_refs", index.put(JSONObject().put("step", key).put("action_id", id)))
    }

    private fun receipt(row: JSONObject, ref: JSONObject, lookup: (String) -> JSONObject?): JSONObject? {
        val id = ref.getString("action_id")
        val action = lookup(id) ?: return null
        requireWindow(action, row.getString("owner"), row.getString("source_chat"))
        require(action.getString("id") == id && action.getString("activity_id") == row.getString("id") &&
            action.getString("activity_step") == ref.getString("step")) { "原操作与活动不匹配" }
        return action
    }

    /** Only a verified failed/denied operation permits a deliberate new attempt.
     * A missing final receipt, cancellation or partial result is not proof of failure. */
    fun previous(row: JSONObject, key: String, retryOf: String?, lookup: (String) -> JSONObject?): JSONObject? {
        if (!row.has("resumed_at")) return null
        val index = row.optJSONArray("operation_refs") ?: return null
        val ref = (index.length() - 1 downTo 0).asSequence().map { index.getJSONObject(it) }
            .firstOrNull { it.getString("step") == key } ?: return null
        val action = requireNotNull(receipt(row, ref, lookup)) { "原操作回执无法核实，不能重复执行" }
        // Identical calls intentionally made within the current run still have
        // separate invocation IDs. The original frame's own gate handles retries.
        if (action.optInt("activity_run") == row.optInt("resume_count")) return null
        if (retryOf == action.getString("id") && action.optString("status") in setOf("failed", "denied") &&
            action.optJSONObject("receipt")?.optBoolean("success", true) == false) return null
        return action
    }

    fun summary(row: JSONObject, lookup: (String) -> JSONObject?): JSONObject {
        val result = JSONObject()
        for (name in listOf("id", "phase", "last_interruption", "choice", "tools_used", "resumed_at"))
            if (row.has(name)) result.put(name, row.get(name))
        val refs = row.optJSONArray("operation_refs")
        if (refs != null) {
            val receipts = (refs.length() - 1 downTo 0).take(3).map { i ->
                val ref = refs.getJSONObject(i)
                // An index without this device's receipt is neither success nor
                // permission to repeat the operation.
                val action = receipt(row, ref, lookup) ?: return@map JSONObject()
                    .put("action_id", ref.getString("action_id")).put("status", "unverified")
                JSONObject().put("action_id", action.getString("id"))
                    .put("tool", action.getJSONObject("request").getString("tool").take(40))
                    .put("status", if (action.optJSONObject("receipt") == null) "unknown_or_in_progress" else action.getString("status"))
            }
            result.put("recent_receipts", JSONArray(receipts)).put("operation_count", refs.length())
        }
        for (field in listOf("motivation", "progress", "obstacle", "next_step", "choice_note", "progress_note", "event")) {
            if (!row.has(field)) continue
            result.put(field, row.getString(field).take(60))
            if (result.toString().length > 1200) result.remove(field)
        }
        return result
    }
}
