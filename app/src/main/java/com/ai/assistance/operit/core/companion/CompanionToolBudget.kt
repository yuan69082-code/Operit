package com.ai.assistance.operit.core.companion

import java.util.concurrent.atomic.AtomicInteger

/** Expected wake limits are admission decisions, not application failures. */
internal class CompanionToolBudget(private val limit: Int = ORDINARY_LIMIT) {
    companion object { const val ORDINARY_LIMIT = 12 }

    private val count = AtomicInteger()
    val used: Int get() = count.get()

    // Already admitted against the persistent slot counter, retain the normal activity log.
    fun countWander() { count.incrementAndGet() }

    fun reset(alreadyUsed: Int = 0) { require(alreadyUsed >= 0); count.set(alreadyUsed) }

    fun admit(tool: String, action: String?): Boolean {
        if (tool == "companion_bug" && action == "report") return true
        // Keep explicit scheduling/closing available after the ordinary tool quota.
        // Contact and exploration adapters both write to the unified calendar.
        if (tool == "companion_life" && action == "runtime_wait" ||
            tool == "companion_schedule" && action in setOf("schedule", "set", "cancel", "predict", "wake", "extend_sleep", "request_extension") ||
            tool == "companion_explore" && action in setOf("schedule", "pause")) return true
        while (true) {
            val current = count.get()
            if (current >= limit) return false
            if (count.compareAndSet(current, current + 1)) return true
        }
    }
}
