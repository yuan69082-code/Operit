package com.ai.assistance.operit.core.memory

import org.json.JSONObject

/** A durable selection is scoped to the server's bound subject. Only the
 * selected phone receives a short-lived proof. Never persist that proof. */
internal class DailyMemoryOwner private constructor(
    val owner: String,
    val generation: Long,
    val fence: JSONObject?,
    val until: Long,
) {
    // Sent to the running turn instead of the server credential. The same
    // assignment can recover after process death, but a later transfer cannot
    // authorize a reply begun before the user switched, even on an A→B→A trip.
    val fingerprint: String = fence?.let {
        DailyMemoryContract.hash("$generation:" + it.getString("token"))
    }.orEmpty()

    fun state(enabled: Boolean): String = when {
        !enabled -> "paused"
        owner == "this_device" -> "writer"
        owner == "other_device" -> "reader"
        else -> "unassigned"
    }

    fun accepts(snapshot: String?, now: Long): Boolean =
        fence != null && now < until && snapshot == fingerprint

    companion object {
        fun request(device: String, action: String, expected: Long?): JSONObject {
            require(action in setOf("status", "select", "release", "rotate"))
            require(if (action == "status") expected == null else expected != null && expected >= 0)
            return JSONObject().put("device", device).put("action", action)
                .put("expected_generation", expected ?: JSONObject.NULL)
        }

        fun read(result: JSONObject, start: Long): DailyMemoryOwner {
            require(result.getInt("protocol") == 2) { "请先更新双机同步服务以支持手动指定整理手机。" }
            val owner = result.getString("owner")
            val generation = result.getLong("generation")
            require(generation >= 0)
            if (owner != "this_device") {
                require(owner == "other_device" || owner == "unassigned")
                require(!result.has("token"))
                return DailyMemoryOwner(owner, generation, null, 0L)
            }
            val token = result.getString("token")
            val seconds = result.getLong("valid_for_seconds")
            require(token.isNotBlank() && seconds in 3L..90L)
            val fence = JSONObject().put("generation", generation).put("token", token)
            return DailyMemoryOwner(owner, generation, fence, start + seconds * 1000L - 2000L)
        }
    }
}
