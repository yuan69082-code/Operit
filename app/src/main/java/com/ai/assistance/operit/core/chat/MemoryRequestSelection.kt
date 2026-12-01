package com.ai.assistance.operit.core.chat

import org.json.JSONObject

/** Filters only our bundled memory attachment; raw user text and stored history are untouched. */
internal object MemoryRequestSelection {
    private val attachment = Regex("<attachment\\b[^>]*\\bid=\"message_insert_extra_bundle_[^\"]*\"[^>]*>[\\s\\S]*?</attachment>")
    private val entry = Regex("\\[\\[operit-memory:([^:\\]]+):(\\d+)]]([\\s\\S]*?)\\[\\[/operit-memory]]")
    private val excerpt = Regex("\\[\\[operit-memory-text]]([\\s\\S]*?)\\[\\[/operit-memory-text]]")
    private fun plain(text: String) = text.replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
        .replace(Regex("\\s+"), " ").trim()

    fun filter(input: String, sources: Collection<String>): String {
        val selected = sources.map { JSONObject(it) }.filter { it.optString("type") == "memory_record" }
        // One bounded allowance for ordinary memories across host selection and the optional
        // extra-info hook. Subject states keep their existing separate whole-object budget.
        var remaining = (4000 - selected.sumOf { it.toString().length }).coerceAtLeast(0)
        val delivered = selected.associate { row ->
            val locator = row.getJSONObject("locator")
            (locator.getString("uuid") + ":" + locator.getInt("revision")) to plain(row.getString("text"))
        }.toMutableMap()
        return attachment.replace(input) { bundle ->
            entry.replace(bundle.value) { match ->
                val key = match.groupValues[1] + ":" + match.groupValues[2]
                val text = excerpt.find(match.groupValues[3])?.groupValues?.get(1)?.let(::plain)
                val same = text != null && delivered[key]?.contains(text) == true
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
    }
}
