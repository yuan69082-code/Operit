package com.ai.assistance.operit.api.chat.llmprovider

/**
 * One reader per HTTP response. SSE joins data fields with LF. These three
 * protocols carry one JSON object per event, so a closed object can also be
 * delivered immediately for compatible endpoints that omit blank separators.
 * A closed object is NOT a response completion signal.
 */
internal class SseJsonFrames {
    private var pending: StringBuilder? = null
    private var depth = 0
    private var discard = false

    fun accept(line: String): String? {
        if (line.isEmpty()) {
            reset()
            return null
        }
        val field = when {
            line == "data" -> ""
            line.startsWith("data:") -> line.substring(if (line.getOrNull(5) == ' ') 6 else 5)
            else -> return null // comments, event, id, retry
        }
        if (field.trim() == "[DONE]") {
            reset()
            return "[DONE]"
        }
        if (discard || (pending == null && field.isBlank())) return null

        // Scan only the new field. A closing brace in output text, an escaped
        // quote, or a nested object ending a line must not end this frame.
        var quoted = false
        var escaped = false
        for (ch in field) {
            when {
                escaped -> escaped = false
                quoted && ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                quoted -> Unit
                ch == '{' || ch == '[' -> depth++
                ch == '}' || ch == ']' -> depth--
            }
        }
        // A raw LF inside a JSON string is invalid. Never splice it into a
        // different event or manufacture a count from fragments across blanks.
        if (quoted || depth < 0) {
            reset()
            return null
        }
        val buffer = pending
        if (depth == 0 && buffer == null) return field

        // Bound only the newly introduced multiline buffer. Mirror the Gemini
        // envelope adapter's event limit without retrying a malformed frame.
        if ((buffer?.length ?: 0).toLong() + field.length + 1 > 16 * 1024 * 1024) {
            reset()
            discard = true
            return null
        }
        val joined = buffer?.append('\n') ?: StringBuilder()
        joined.append(field)
        if (depth == 0) {
            reset()
            return joined.toString()
        }
        pending = joined
        return null
    }

    private fun reset() {
        pending = null
        depth = 0
        discard = false
    }
}
