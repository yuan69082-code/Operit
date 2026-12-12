package com.ai.assistance.operit.core.memory

import com.ai.assistance.operit.core.tools.MemoryQueryResultData
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.ChatUtils
import org.json.JSONObject

/** Bind only successful, unmodified native returns. A lookup, a write and a re-read
 * of a previous receipt have different meanings. Never infer a read from prose. */
internal object MemoryToolTrace {
    private val actions = setOf("search", "get", "story", "timeline", "history", "source", "links", "thread_get")
    fun reads(results: List<ToolResult>, normalized: String): List<String> = buildList {
        for (result in results) {
            val action = result.memoryReadAction ?: continue
            if (action !in actions || !result.success || result.executionStatus in
                setOf("unknown", "partial", "failed", "cancelled", "denied")) continue
            val output = result.result.toString()
            if (output.isBlank() || !normalized.contains(output)) continue
            val details = mutableListOf<JSONObject>()
            fun record(id: String, version: Int, title: String, kind: String = "record") {
                if (id.isBlank()) return
                details.add(JSONObject().put("lane", "active").put("why", action).put("title", title.take(160))
                    .put(if (kind == "record") "uuid" else "reference", id).put("kind", kind)
                    .apply { if (version > 0) put("revision", version) })
            }
            val value = result.result
            if (value is MemoryQueryResultData) {
                for (item in value.memories) item.uuid?.let { record(it, item.revision, item.title) }
            } else {
                val body = try { JSONObject(output) } catch (_: org.json.JSONException) { continue }
                if (action in setOf("get", "story")) record(body.optString("uuid"), body.optInt("version"), body.optString("title"))
                if (action == "source") record(body.optString("id"), 0, "核对原话", "source")
                if (action == "thread_get") record(body.optString("id"), body.optInt("version"), body.optString("title"), "thread")
                if (action == "links") record(body.optString("uuid"), body.optInt("version"), "查看关联", "links")
                if (action in setOf("search", "story", "timeline", "history")) {
                    for (row in body.optJSONArray("items")?.memoryRows().orEmpty()) {
                        val history = action == "history"
                        val title = if (row.has("memory")) row.getJSONObject("memory").optString("title") else row.optString("title")
                        record(if (history) body.optString("uuid") else row.optString("uuid"),
                            row.optInt("version"), title, if (history) "history" else "record")
                    }
                }
            }
            // Charge the actual tool text once per call, even when multiple records were returned.
            details.firstOrNull()?.put("tokens", ChatUtils.estimateTokenCount(output))
            addAll(details.map { it.toString() })
        }
    }
}
