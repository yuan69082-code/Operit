package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** A subject's optional stance on one promise or share. Original words and the
 * reason stay in the experience versions. No timer, reminder, or emotional update. */
internal object ExperienceFollowUp {
    private const val KEY = "follow_up"
    val states = setOf("waiting", "received", "released")

    fun apply(data: JSONObject, old: JSONObject?, action: JSONObject, content: JSONObject, delivered: Set<String>) {
        val prior = old?.getJSONObject("content")?.optJSONObject(KEY)
        if (!action.has(KEY)) {
            if (prior != null) content.put(KEY, prior)
            return
        }
        SubjectContracts.expect(action.getString("kind") == "experience", KEY, "EXPERIENCE_REQUIRED",
            "跟进写在原experience，方向用related关联。")
        val patch = action.optJSONObject(KEY) ?: throw InternalStateReportIssue("input", KEY, "EXPECTED_OBJECT")
        SubjectContracts.fields(patch, setOf("kind", "state"), KEY)
        val state = SubjectContracts.choice(patch, "state", states, "follow_up.state")
        val change = action.optJSONObject("development")
        val version = (old?.getInt("version") ?: 0) + 1
        val next = if (prior == null) {
            val kind = SubjectContracts.choice(patch, "kind", setOf("promise", "share"), "follow_up.kind")
            val event = content.optJSONObject("development")
            SubjectContracts.expect(event?.optString("kind") == "occurrence" && state != "received",
                KEY, "FOLLOW_UP_ORIGIN", "在已核实的明确承诺或实际分享上选择等待或不等。想法、猜测和计划不能当成已经发生。")
            val origin = if (change == null) requireNotNull(old).getJSONObject("content") else content
            val bindings = origin.getJSONObject("bindings")
            val ref = requireNotNull(event).optJSONObject("source_anchor")?.getString("evidence")
            val sources = if (ref == null) bindings.keys().asSequence() else sequenceOf(ref)
            // A subject may first record an old share after the reply was sent.
            // Order the two host sources, never the time it took to write a note.
            val at = sources.mapNotNull { id ->
                val binding = bindings.optJSONObject(id) ?: return@mapNotNull null
                val snapshot = binding.optJSONObject("snapshot")
                when {
                    binding.optString("source") in setOf("user_message", "group_context") && (change == null || id in delivered) ->
                        InternalStateEngine.rows(data, "events").firstOrNull { it.getString("id") == id }?.let(::sourceTime)
                    binding.optString("type") == "saved_chat_excerpt" -> snapshot?.getLong("at")
                    binding.optString("type") == "actual_operation" && snapshot != null &&
                        JSONObject(snapshot.getString("text")).optString("execution") == "completed" -> snapshot.getLong("at")
                    else -> null
                }
            }.maxOrNull()
            SubjectContracts.expect(at != null, KEY, "FOLLOW_UP_ORIGIN",
                "请核对实际消息或已完成的操作。失败、待执行和结果未知的操作不能证明已分享或承诺。")
            JSONObject().put("kind", kind).put("event_id", event.getString("event_id"))
                .put("origin_version", if (change == null) version - 1 else version)
                .put("source_at", requireNotNull(at))
        } else {
            SubjectContracts.expect(!patch.has("kind") || patch.opt("kind") == prior.getString("kind"),
                "follow_up.kind", "FOLLOW_UP_CHANGED", "同一跟进不能换成另一件事，另一次分享或承诺另建经历。")
            SubjectContracts.expect(change == null || change.optString("event_id") == prior.getString("event_id"),
                "development.event_id", "FOLLOW_UP_CHANGED", "沿用跟进中的原event_id。")
            JSONObject(prior.toString())
        }
        if (state == "received") {
            SubjectContracts.expect(change?.optString("kind") in setOf("continuation", "explanation", "repair", "correction"),
                "development", "FEEDBACK_REQUIRED", "收到回应须提交同一事件的进展和对方的逐字原话，不能算成又发生一次。")
            verifyFeedback(data, requireNotNull(change), content.getJSONObject("bindings"), delivered, next.getLong("source_at"))
            next.put("feedback_version", version)
        } else if (next.has("feedback_version")) {
            SubjectContracts.expect(change?.optString("kind") == "correction", "development.kind", "FEEDBACK_CORRECTION",
                "已收到的回应保留在原记录。错归回应须用correction说明。")
            next.remove("feedback_version")
        }
        content.put(KEY, next.put("state", state))
    }

    private fun sourceTime(source: JSONObject): Long = when {
        source.has("message_source_at") -> source.getLong("message_source_at")
        source.has("contact_at") -> source.getLong("contact_at")
        else -> source.getLong("at")
    }

    private fun verifyFeedback(data: JSONObject, change: JSONObject, bindings: JSONObject, delivered: Set<String>, origin: Long) {
        val path = "development.source_anchor"
        val anchor = change.optJSONObject("source_anchor")
            ?: throw InternalStateReportIssue("input", path, "FEEDBACK_REQUIRED", "填本轮读到的用户回应{evidence,quote}。")
        SubjectContracts.fields(anchor, setOf("evidence", "quote"), path)
        val ref = SubjectContracts.text(anchor, "evidence", 180, path = "$path.evidence")
        val quote = SubjectContracts.text(anchor, "quote", 1000, path = "$path.quote")
        val binding = bindings.optJSONObject(ref)
        val message = when {
            binding?.optString("source") == "user_message" && ref in delivered ->
                InternalStateEngine.rows(data, "events").firstOrNull { it.getString("id") == ref }
            binding?.optString("type") == "saved_chat_excerpt" && binding.optString("author") == "user" ->
                binding.getJSONObject("snapshot")
            else -> null
        }
        SubjectContracts.expect(message != null, "$path.evidence", "USER_FEEDBACK_REQUIRED",
            "必须是本轮evidence中实际读到的用户消息。自己的话、工具回执和猜测不能代替。")
        val source = requireNotNull(message)
        SubjectContracts.expect(sourceTime(source) > origin, "$path.evidence", "FEEDBACK_BEFORE_ORIGIN", "承诺或分享之前的消息不算对它的回应。")
        val text = source.getString(if (binding?.optString("source") == "user_message") "detail" else "text")
        SubjectContracts.expect(text.contains(quote), "$path.quote", "QUOTE_NOT_IN_SOURCE", "反馈引文必须逐字出自已读的用户原话。")
    }

    fun brief(content: JSONObject): String {
        val item = content.optJSONObject(KEY) ?: return ""
        val kind = if (item.getString("kind") == "share") "分享" else "承诺"
        val state = when (item.getString("state")) {
            "waiting" -> "在等回应，不必追问"
            "received" -> "已收到回应 v${item.getInt("feedback_version")}，不代表已解决"
            "released" -> "不再等待"
            else -> error("无效跟进状态")
        }
        return "$kind v${item.getInt("origin_version")} · ${item.getString("event_id")} · $state" +
            content.optString("purpose").takeIf { it.isNotBlank() }?.let { " · 初衷 ${it.take(100)}" }.orEmpty()
    }
}
