package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Source equality does not imply meaning equality. Never collapse an interpretation into fact. */
internal object MaterialEvidence {
    private fun keys(row: JSONObject): Set<String> = row.optJSONArray("evidence_keys")?.let { a ->
        (0 until a.length()).map { a.getString(it) }.toSet()
    }.orEmpty()
    private fun text(row: JSONObject) = row.optString("text").replace(Regex("\\s+"), " ").trim()
    private fun sameRecord(a: JSONObject, b: JSONObject): Boolean {
        val x = a.optJSONObject("locator") ?: return false
        val y = b.optJSONObject("locator") ?: return false
        if (a.optString("owner").isBlank()) return false
        val fields = if (x.has("uuid") && a.optString("type") == "memory_record" &&
            b.optString("type") == "memory_record") listOf("uuid", "revision") else listOf("kind", "id", "version")
        return fields.all { !x.isNull(it) && x.get(it) == y.opt(it) } &&
            listOf("profile", "chat_id", "local_chat", "parent").all { x.opt(it) == y.opt(it) }
    }

    /** Only suppress a body after a covering record actually fit in some lane. A
     * common ancestor alone says nothing about two descendants' emotions. */
    fun covers(other: JSONObject, row: JSONObject): Boolean {
        if (row.optString("owner") != other.optString("owner") ||
            row.optString("local_chat") != other.optString("local_chat") ||
            row.optString("status") != other.optString("status") ||
            !row.has("text") || !other.has("text")) return false
        val rawPair = setOf(row.optString("type"), other.optString("type")) == setOf("saved_chat_excerpt", "memory_record")
        val same = sameRecord(row, other)
        if (!same && !(rawPair && keys(row).intersect(keys(other)).isNotEmpty())) return false
        if (same && !keys(other).containsAll(keys(row))) return false
        val body = text(row)
        return body.isNotEmpty() && (same && body == text(other) || body.length >= 8 && text(other).contains(body))
    }
    fun duplicateOf(rows: List<JSONObject>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        // Richer text first; ties use the original order. Keep distinct historical excerpts.
        val kept = mutableListOf<JSONObject>()
        for (row in rows.sortedByDescending { text(it).length }) {
            val duplicate = kept.firstOrNull { covers(it, row) }
            if (duplicate != null) result[row.getString("id")] = duplicate.getString("id") else kept += row
        }
        return result
    }
    fun decision(row: JSONObject, selected: Boolean, reason: String, lane: String): JSONObject = JSONObject()
        .put("id", row.optString("id", row.optString("record_id")))
        .put("lane", lane).put("type", row.optString("type", row.optString("storage_kind")))
        .put("selected", selected).put("reason", reason)
        .put("selection_reason", row.optString("selection_reason"))
        .put("read_level", when {
            row.optString("type") == "title_index_only" || row.has("body_read") && !row.optBoolean("body_read") -> "title_only"
            row.optBoolean("excerpt") || row.has("complete_record") && !row.optBoolean("complete_record") -> "excerpt"
            row.optString("type") == "memory_record" -> "memory_record"
            else -> "provided_record"
        }).put("locator", row.optJSONObject("locator") ?: JSONObject.NULL)
        .put("characters", row.toString().length)
}
