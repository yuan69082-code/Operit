package com.ai.assistance.operit.core.chat

import org.json.JSONObject

/** Filters only our bundled memory attachment; raw user text and stored history are untouched. */
internal object MemoryRequestSelection {
    private val attachment = Regex("<attachment\\b[^>]*\\bid=\"message_insert_extra_bundle_[^\"]*\"[^>]*>[\\s\\S]*?</attachment>")
    private val entry = Regex("\\[\\[operit-memory:([^:\\]]+):(\\d+)]]([\\s\\S]*?)\\[\\[/operit-memory]]")
    private val excerpt = Regex("\\[\\[operit-memory-text]]([\\s\\S]*?)\\[\\[/operit-memory-text]]")
    private val evidence = Regex("\\[\\[operit-memory-evidence]]([\\s\\S]*?)\\[\\[/operit-memory-evidence]]")
    private fun plain(text: String) = text.replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
        .replace(Regex("\\s+"), " ").trim()

    // Compare the complete tagged excerpt, not just the UUID. Two distinct
    // passages of the same record, or two revisions, can both matter.
    fun uniqueEntries(input: String, seen: MutableSet<String>) = entry.replace(input) {
        if (seen.add(it.value)) it.value else ""
    }

    data class Selection(val text: String, val decisions: List<String>)
    fun filter(input: String, sources: Collection<String>): String = select(input, sources).text
    fun select(input: String, sources: Collection<String>): Selection {
        val decisions = mutableListOf<String>()
        val sourceRows = sources.map { JSONObject(it) }
        val selected = sourceRows.filter { it.optString("type") == "memory_record" }
        // One bounded allowance for ordinary memories across host selection and the optional
        // extra-info hook. Subject states keep their existing separate whole-object budget.
        var remaining = (4000 - selected.sumOf { it.toString().length }).coerceAtLeast(0)
        val delivered = selected.associate { row ->
            val locator = row.getJSONObject("locator")
            (locator.getString("uuid") + ":" + locator.getInt("revision")) to plain(row.getString("text"))
        }.toMutableMap()
        val output = attachment.replace(input) { bundle ->
            entry.replace(bundle.value) { match ->
                val key = match.groupValues[1] + ":" + match.groupValues[2]
                val text = excerpt.find(match.groupValues[3])?.groupValues?.get(1)?.let(::plain)
                val evidenceKeys = evidence.find(match.groupValues[3])?.groupValues?.get(1)?.let { org.json.JSONArray(plain(it)) }
                val sameSource = evidenceKeys != null && sourceRows.any { row ->
                    val keys = row.optJSONArray("evidence_keys")
                    keys != null && row.optString("type") in setOf("memory_record", "saved_chat_excerpt") &&
                        (0 until evidenceKeys.length()).any { index -> (0 until keys.length()).any { keys.getString(it) == evidenceKeys.getString(index) } } &&
                        text != null && plain(row.optString("text")).contains(text)
                }
                val same = text != null && (delivered[key]?.contains(text) == true || sameSource)
                val accepted = !same && match.value.length <= remaining
                decisions.add(JSONObject().put("id", key).put("lane", "extra_information_memory")
                    .put("selected", accepted).put("read_level", "excerpt")
                    .put("reason", if (same) "duplicate_of_host_or_attachment" else if (!accepted) "ordinary_memory_budget" else "selected_within_budget")
                    .put("characters", match.value.length).put("tokens", com.ai.assistance.operit.util.ChatUtils.estimateTokenCount(match.value))
                    .put("locator", JSONObject().put("uuid", match.groupValues[1])
                        .put("revision", match.groupValues[2].toInt())).toString())
                when {
                    same -> ""
                    match.value.length > remaining -> ""
                    else -> {
                        remaining -= match.value.length
                        if (text != null) delivered[key] = text
                        match.value
                    }
                }
            }
        }
        return Selection(output, decisions)
    }
}
