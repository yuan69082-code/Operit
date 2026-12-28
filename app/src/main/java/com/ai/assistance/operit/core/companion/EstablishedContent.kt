package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** A user-opened submission window, not an adoption timer. Stored with the assistant's
 * authoritative metadata so model/window changes and normal backup restore cannot reset it. */
internal object EstablishedContent {
    const val ORIGIN = "established_import"
    const val DURATION = 48L * 60 * 60 * 1000

    /** Resolve under the existing subject update lock. Closed envelopes retain their
     * original value and digest, but are never live proposals. An explicit new proposal
     * gets a deterministic successor so repeating the same tap or sync cannot fork it. */
    internal data class Submission(val id: String, val receipt: JSONObject? = null)

    /** CompanionStore.read already applied this phone's last commit to the archive
     * before entering the user update. That journal may predate a peer's closure.
     * Read the committed heads until this operation starts its own journal. */
    internal fun <T> withCommittedRows(data: JSONObject, operation: (JSONObject) -> T): T {
        val previous = data.remove("category_commit")
        return try {
            operation(data)
        } finally {
            if (previous != null && !data.has("category_commit")) data.put("category_commit", previous)
        }
    }

    internal fun resolve(
        data: JSONObject, owner: String, initialId: String, digest: String, target: String,
        proposeAgainAfter: String?,
    ): Submission {
        var id = initialId
        var envelope = CategoryEvents.row(data, "inner_pending", id)
        if (envelope == null) {
            check(proposeAgainAfter == null) { "没有找到原来的提交，请重新查看候选。" }
            return Submission(id)
        }
        while (true) {
            val saved = requireNotNull(envelope).getJSONObject("value")
            require(saved.optString("owner") == owner && saved.optString("id") == id &&
                saved.optString("submission_digest") == digest && saved.getJSONObject("record").getString("id") == target) {
                "提交标识已存在且内容不同；改写请作为新候选版本提交"
            }
            val closed = envelope.optBoolean("closed")
            val current = InnerStructure.record(data, target)
            val operation = InternalStateEngine.rows(data, "inner_history").lastOrNull {
                it.optString("owner") == owner && it.optString("candidate_id") == id &&
                    it.optString("operation") in setOf("discarded", "superseded", "adopted")
            }?.optString("operation")
            if (!closed) {
                // The document and category heads can arrive in separate sync packets.
                val state = if (operation == null && current?.optString("candidate_id") != id) "pending" else "changed"
                return Submission(id, receipt(id, state))
            }
            val successor = InnerStructure.hash("$owner:renew:$id")
            val next = CategoryEvents.row(data, "inner_pending", successor)
            if (next != null) {
                id = successor
                envelope = next
                continue
            }
            // The history tail can be compacted or arrive separately from a peer.
            // A closed envelope alone does not explain why the candidate disappeared.
            val state = when {
                current?.optString("candidate_id") == id || operation == "adopted" -> "adopted"
                operation == "superseded" -> "replaced"
                operation == "discarded" -> "withdrawn"
                else -> "closed"
            }
            val eligible = state in setOf("withdrawn", "closed") && !saved.has("replaces") &&
                saved.optInt("expected_version", -1) == (current?.optInt("version") ?: 0)
            val expired = eligible && saved.optString("origin") == ORIGIN &&
                status(data, System.currentTimeMillis()).optString("status") != "open"
            val mayPropose = eligible && !expired
            if (mayPropose && proposeAgainAfter == id) return Submission(successor)
            val result = receipt(id, state).put("can_propose_again", mayPropose)
            if (expired) result.put("notice", result.getString("notice") + "已有内容承接窗口未开放。")
            return Submission(id, result)
        }
    }

    internal fun receipt(id: String, state: String): JSONObject {
        val notice = when (state) {
            "new" -> "已新增候选，尚未采用。"
            "pending" -> "本机已有这条候选，本次没有新增。"
            "withdrawn" -> "这条候选已撤下，本次没有新增。"
            "replaced" -> "这份候选已被新版替换，本次没有新增。"
            "adopted" -> "这份候选曾经被采用，本次没有新增。"
            "closed" -> "这份提交已结束，原因未留存。本次没有新增。"
            "changed" -> "这份提交的状态与历史暂时不一致，本次没有新增。请刷新后查看。"
            else -> error("候选回执状态不明")
        }
        return JSONObject().put("candidate_id", id).put("saved", state == "new" || state == "pending")
            .put("replayed", state != "new").put("candidate_state", state).put("notice", notice)
    }
    fun open(data: JSONObject, owner: String, now: Long): JSONObject {
        val root = InnerStructure.root(data)
        root.optJSONObject("established_window")?.let { return JSONObject(it.toString()) }
        return JSONObject().put("owner", owner).put("opened_at", now).put("closes_at", Math.addExact(now, DURATION))
            .put("opened_by", "user").put("submitted", 0L).put("last_observed_at", now)
            .also { root.put("established_window", it) }
    }
    fun status(data: JSONObject, now: Long): JSONObject {
        val w = InnerStructure.root(data).optJSONObject("established_window")
            ?: return JSONObject().put("status", "not_opened")
        val at = maxOf(now, w.getLong("last_observed_at"))
        return JSONObject(w.toString()).put("status", if (at < w.getLong("closes_at")) "open" else "closed")
            .put("remaining_ms", maxOf(0L, w.getLong("closes_at") - at))
    }
    fun declaration(data: JSONObject, owner: String, candidate: String, family: String, now: Long, formedAt: Long?): JSONObject {
        val w = requireNotNull(InnerStructure.root(data).optJSONObject("established_window")) { "请先由园园开启该助手的48小时已有内容承接窗口" }
        require(w.getString("owner") == owner && maxOf(now, w.getLong("last_observed_at")) < w.getLong("closes_at")) { "已有内容提交窗口已截止；此前候选仍可在后续正常轮次采用" }
        if (formedAt != null) require(formedAt <= now && formedAt >= 0) { "历史形成时间不能是未来" }
        w.put("last_observed_at", maxOf(now, w.getLong("last_observed_at")))
        w.put("submitted", Math.addExact(w.getLong("submitted"), 1L))
        return JSONObject().put("source", ORIGIN).put("label", "已有确定内容导入/写入")
            .put("family", family).put("owner", owner).put("candidate_id", candidate).put("submitted_at", now)
            .put("formed_at", formedAt ?: JSONObject.NULL).put("original_evidence_verified", false)
    }
}
