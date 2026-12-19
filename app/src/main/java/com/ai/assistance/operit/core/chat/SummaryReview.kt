package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.data.model.ChatMessage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** No summary may leave this gate until the reviewer explicitly accepts a final text. */
internal object SummaryReview {
    suspend fun finalize(draft: String, review: suspend (String) -> String): String {
        if (draft.isBlank()) throw SummaryGain.Empty("压缩草稿为空，原上下文已保留。")
        val response = withTimeoutOrNull(300_000) { review(draft) }
            ?: error("AI 审阅超时，本次未压缩，原上下文已保留。")
        currentCoroutineContext().ensureActive()
        // Explicit text decisions avoid escaping an entire revised summary as JSON.
        // Arbitrary prose or quoted examples are never interpreted as approval.
        val text = response.replace("\r\n", "\n").trim().removeSurrounding("```text\n", "\n```")
        if (text == "<summary_review>approve</summary_review>") return draft
        if (text == "<summary_review>reject</summary_review>") error("AI 未批准这次压缩，原上下文已保留。")
        val revision = "<summary_review>revise</summary_review>\n"
        if (text.isBlank() || text == revision.trimEnd()) {
            throw SummaryGain.Empty("AI 未返回明确的审阅正文，未执行压缩。")
        }
        if (text.startsWith(revision)) {
            return text.removePrefix(revision).trim().also {
                if (it.isBlank()) throw SummaryGain.Empty("AI 未返回修改后的完整摘要，未执行压缩。")
            }
        }
        val json = text.removeSurrounding("```json\n", "\n```").removeSurrounding("```\n", "\n```").trim()
        require(json.startsWith("{") && json.endsWith("}")) { "AI 未返回明确的审阅决定，原上下文已保留。请重试审阅。" }
        val result = try { JSONObject(json) } catch (_: org.json.JSONException) {
            error("AI 审阅格式不完整，原上下文已保留。请重试审阅。")
        }
        return when (result.optString("decision")) {
            "approve" -> {
                require(!result.has("summary") || result.get("summary") == "") {
                    "审阅结果同时包含确认和修改，未执行压缩。"
                }
                draft
            }
            "revise" -> {
                val revised = result.opt("summary")
                if (revised !is String || revised.isBlank()) throw SummaryGain.Empty("AI 未返回修改后的完整摘要，未执行压缩。")
                revised.trim()
            }
            "reject" -> error("AI 未批准这次压缩，原上下文已保留。")
            else -> error("AI 未返回有效审阅决定，原上下文已保留。")
        }
    }

    fun canCommit(
        expected: List<ChatMessage>, current: List<ChatMessage>,
        beforeTimestamp: Long, afterTimestamp: Long?
    ): Boolean = commitMismatchReason(expected, current, beforeTimestamp, afterTimestamp) == null

    // Log only structural differences, never the user's chat text.
    fun commitMismatchReason(
        expected: List<ChatMessage>, current: List<ChatMessage>,
        beforeTimestamp: Long, afterTimestamp: Long?
    ): String? {
        if (expected.lastOrNull()?.timestamp != beforeTimestamp) return "invalid_source_boundary"
        if (afterTimestamp != null && afterTimestamp <= beforeTimestamp) return "invalid_anchor_order"
        val source = expected.filter { it.sender in setOf("user", "ai", "summary") }
        if (source.isEmpty()) return "empty_source"
        val from = source.minOf { it.timestamp }
        val until = source.maxOf { it.timestamp }
        val actual = current.filter {
            it.timestamp in from..until && it.sender in setOf("user", "ai", "summary")
        }
        if (source.size != actual.size) return "source_count_expected=${source.size}_actual=${actual.size}"

        // The SQL source and a second range query must represent the same *set* of
        // immutable messages. Equal-timestamp rows may arrive in a different order.
        // Compare the complete content and attribution; never waive real edits.
        val order = compareBy<ChatMessage>({ it.timestamp }, { it.sender }, { it.roleName }, { it.content })
        val orderedSource = source.sortedWith(order)
        val orderedActual = actual.sortedWith(order)
        for (i in orderedSource.indices) {
            val a = orderedSource[i]
            val b = orderedActual[i]
            if (a.timestamp != b.timestamp) return "timestamp_mismatch_at=$i"
            if (a.sender != b.sender) return "sender_mismatch_at=$i"
            if (a.roleName != b.roleName) return "role_mismatch_at=$i"
            if (a.content != b.content) return "content_mismatch_at=$i"
        }
        return null
    }

    // Changes outside the reviewed slice (such as a newly appended reply) do not invalidate it.
    // Edits, deletion, alternate replies and another summary inside the slice do.
    fun sourceUnchanged(expected: List<ChatMessage>, current: List<ChatMessage>): Boolean =
        expected.isNotEmpty() &&
            commitMismatchReason(expected, current, expected.last().timestamp, null) == null
}
