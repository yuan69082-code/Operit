package com.ai.assistance.operit.core.companion

/** The UI ID belongs to the message, never to an attempt or its text. */
internal object InboxHandoff {
    fun id(chat: String, queueId: Long) = "queue-$chat-$queueId"

    // Owned by one running request. An idle chat cannot leave a signal behind
    // for the next request, and no incoming text is copied into the tool stream.
    class Boundary(private val role: String, private val chat: String) {
        @Volatile private var requested = false
        fun request(owner: String, source: String) {
            if (role == owner && chat == source) requested = true
        }
        fun canYield(statuses: List<String?>): Boolean =
            requested && statuses.isNotEmpty() && statuses.all { it == "completed" }
    }

    fun mayFinish(current: String, target: String): Boolean = when (current) {
        "queued" -> target == "unknown" || target == "failed"
        "sending" -> target in setOf("saved", "failed", "unknown", "completed")
        "saved" -> target in setOf("failed", "unknown", "completed")
        "failed" -> target == "queued"
        // Unknown effects require human verification. Completed input is terminal.
        else -> false
    }
}
