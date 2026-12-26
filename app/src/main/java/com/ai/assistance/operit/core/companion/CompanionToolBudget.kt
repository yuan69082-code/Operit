package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.model.AITool
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONException
import org.json.JSONObject

/** Expected wake limits are admission decisions, not application failures. */
internal class CompanionToolBudget(private val limit: Int = ORDINARY_LIMIT) {
    companion object { const val ORDINARY_LIMIT = 12 }

    private val count = AtomicInteger()
    val used: Int get() = count.get()

    // Already admitted against the persistent slot counter, retain the normal activity log.
    fun countWander() { count.incrementAndGet() }

    fun reset(alreadyUsed: Int = 0) { require(alreadyUsed >= 0); count.set(alreadyUsed) }

    fun admit(tool: String, action: String?, target: AITool? = null, slot: Pair<String, JSONObject>? = null,
              activityId: String? = null): Boolean {
        if (tool == "companion_bug" && action == "report") return true
        // Keep explicit scheduling/closing available after the ordinary tool quota.
        // Contact and exploration adapters both write to the unified calendar.
        if (tool == "companion_life" && action == "runtime_wait" ||
            tool == "companion_schedule" && action in setOf("schedule", "set", "cancel", "predict", "wake", "extend_sleep", "request_extension") ||
            tool == "companion_explore" && action in setOf("schedule", "pause")) return true
        while (true) {
            val current = count.get()
            // Keep the normal cost up to the limit. Saving an existing activity's
            // checkpoint must still be possible when the last ordinary tool finishes.
            if (current >= limit) return tool == "companion_life" && target?.name == tool &&
                closesCurrent(target, action, slot, activityId)
            if (count.compareAndSet(current, current + 1)) return true
        }
    }

    private fun closesCurrent(target: AITool, action: String?, slot: Pair<String, JSONObject>?, activityId: String?): Boolean {
        fun parameter(name: String) = target.parameters.firstOrNull { it.name == name }?.value
        if (action != parameter("action")) return false
        if (action == "activity") return activityId != null && parameter("id") == activityId
        if (action != "free_progress" || slot == null) return false
        val details = try { JSONObject(parameter("details") ?: return false) } catch (_: JSONException) { return false }
        return details.opt("date") == slot.first && details.opt("slot_id") == slot.second.getString("id")
    }
}
