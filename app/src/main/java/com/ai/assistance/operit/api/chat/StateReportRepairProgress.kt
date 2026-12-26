package com.ai.assistance.operit.api.chat

import com.ai.assistance.operit.core.companion.InnerStructure
import org.json.JSONArray
import org.json.JSONObject

/** Scoped to one private repair. Only failed validations and completed reads
 * enter this history. Normal thinking, tool calls and accepted drafts never do. */
internal class StateReportRepairProgress {
    private val ids = mutableMapOf<String, Int>()
    private val steps = mutableListOf<Int>()
    private var lastNewStep = -1

    fun rejected(frame: String, reply: String, failure: Exception): Boolean =
        repeated(JSONArray().put("rejected").put(frame).put(reply.trim())
            .put(failure.javaClass.name).put(failure.message))

    // Compare what the model actually read. The host attaches a new timestamp
    // even for an unchanged receipt. A different source, page or result counts.
    fun read(frame: String, lookup: JSONObject, result: String): Boolean =
        repeated(JSONArray().put("read").put(frame).put(lookup).put(result))

    private fun repeated(step: JSONArray): Boolean {
        // The prompt retains six turns, but a cycle can be longer. Intern one
        // digest per distinct step and keep only its local number in the trace.
        val id = ids.getOrPut(InnerStructure.hash(step)) {
            lastNewStep = steps.size
            ids.size
        }
        steps.add(id)
        // Require two complete adjacent runs, e.g. AB|AB. ABA alone must
        // still have the opportunity to submit a valid fourth response. A
        // first occurrence cannot be part of the second run.
        val possible = minOf(steps.size / 2, steps.lastIndex - lastNewStep)
        return (1..possible).any { period ->
            (steps.lastIndex downTo steps.size - period).all { i -> steps[i] == steps[i - period] }
        }
    }
}
