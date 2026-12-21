package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import java.util.Locale
import java.util.PriorityQueue

/** Ranks the current heads only. These are chances to see a subject, never an
 * appraisal of it. Slots belong to the existing thought and short concern lanes. */
internal object RecentRecall {
    private val words = Regex("[a-z0-9_]+|[\\p{L}&&[^\\p{IsHan}]]+")
    private val han = Regex("[\\p{IsHan}]+")
    fun terms(text: String, accepted: Set<String>? = null): Set<String> {
        val lower = text.lowercase(Locale.ROOT)
        val result = mutableSetOf<String>()
        fun add(term: String) { if (accepted == null || term in accepted) result += term }
        words.findAll(lower).forEach { if (it.value.length > 1) add(it.value) }
        han.findAll(lower).forEach { match ->
            val value = match.value
            if (value.length == 1) add(value)
            else for (index in 0 until value.length - 1) add(value.substring(index, index + 2))
        }
        return result
    }

    fun branch(frame: InternalStateFrame, parent: JSONObject): JSONObject {
        val ref = requireNotNull(SubjectOrigins.record(parent)) { "父念头没有有效版本" }
        require(ref.getString("kind") == "thought" && ref.getString("owner") == frame.roleId &&
            parent.optString("local_chat") in setOf("", frame.chatId)) { "父念头不在本助手可读范围" }
        require(frame.materialSources.any { (id, raw) ->
            val source = JSONObject(raw)
            if (source.optString("id") != id || source.optString("type") != "subject_thought") return@any false
            val origin = SubjectOrigins.origin(source, frame.roleId, frame.chatId) ?: return@any false
            origin.getString("kind") == "thought" && origin.getString("id") == ref.getString("id") &&
                origin.getLong("version") == ref.getLong("version")
        }) { "先用 companion_internal_state get section=thought id=父念头ID 读取当前版本" }
        return ref
    }

    private data class Candidate(val row: JSONObject, val reason: String, val hits: Int, val due: Boolean,
                                 val last: Long, val rotation: Long)

    fun select(rows: Sequence<JSONObject>, input: String, now: Long, cursor: Long, limit: Int,
               episodeCues: Map<String, String> = emptyMap()): List<JSONObject> {
        require(limit >= 0)
        if (limit == 0) return emptyList()
        val query = terms(input)
        val order = compareByDescending<Candidate> { it.hits }.thenByDescending { it.due }
            .thenBy { it.last }.thenBy { it.reason == "ACTIVE_CONCERN" }.thenBy { it.rotation }
        val best = PriorityQueue(order.reversed())
        rows.forEachIndexed { index, row ->
            val thought = row.optString("storage_kind") == "thought"
            if (thought) {
                if (row.optString("state") != "sink") return@forEachIndexed
            } else if (row.optString("parent") != "short_term:rotating" ||
                row.optString("status") !in setOf("considering", "active", "uncertain")) return@forEachIndexed
            val scheduled = row.optLong(if (thought) "surface_at" else "review_at")
            val last = row.optLong("last_surface_at")
            val due = scheduled > 0 && scheduled <= now && last < scheduled
            // Throttle only the same revision. A newly due review can still arrive
            // after an early topical reminder. Never lower a feeling or close the record.
            if (!due && last > 0 && now - last < 15 * 60_000L) return@forEachIndexed
            val text = if (thought) row.optString("text") else listOf("brief", "focus", "tags", "progress", "waiting", "cues")
                .joinToString(" ") { row.optString(it) }
            val hits = if (query.isEmpty()) 0 else terms(text, query).size
            val episode = row.optJSONArray("episode_ids")?.let { refs ->
                (0 until refs.length()).firstNotNullOfOrNull { episodeCues[refs.getString(it)] }
            }
            val reason = when {
                hits > 0 -> "CURRENT_INPUT_RELEVANCE"
                due -> "DUE"
                thought -> return@forEachIndexed
                episode != null -> episode
                row.optString("status") in setOf("considering", "uncertain") -> "UNRESOLVED"
                else -> "ACTIVE_CONCERN"
            }
            val candidate = Candidate(row, reason, hits, due, last, Math.floorMod(index.toLong() - cursor, Long.MAX_VALUE))
            best.add(candidate)
            if (best.size > limit) best.remove()
        }
        return best.sortedWith(order).map { candidate ->
            JSONObject(candidate.row.toString()).apply {
                remove("last_surface_at")
                put("surface_reason", candidate.reason)
            }
        }
    }
}
