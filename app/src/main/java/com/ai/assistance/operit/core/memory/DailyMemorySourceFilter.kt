package com.ai.assistance.operit.core.memory

import org.json.JSONObject

/** Streaming source filter. The cursor and parser state commit with the emitted
 * literal spans, so an attachment split across DB reads can never become a quote.
 * Parent offsets are Unicode code points (SQLite substr); evidence offsets inside
 * a saved span are UTF-16 (Kotlin String), explicitly labelled at the tool boundary. */
internal object DailyMemorySourceFilter {
    data class Span(val start: Int, val text: String)
    data class Result(val spans: List<Span>, val consumed: Int, val state: String)
    private fun hidden(name: String) = name in setOf("attachment", "workspace_attachment", "think", "thinking", "search", "meta", "status", "memory") ||
        name == "tool" || name.startsWith("tool_") || name in setOf("operit_state", "operit_state_report",
            "operit_request_context", "operit_state_lookup", "system", "system_status", "toolresult")

    // Never classify a user's own words by keyword. Only a whole machine envelope
    // or a bare tool receipt can be ignored, never a mixed sentence.
    private val receipt = Regex("""(?:\[)?(?:[a-z][a-z0-9_]*_[a-z0-9_]+\s*)?(?:工具调用回执|工具回执|调用回执)(?:已)?(?:完成|成功|失败)(?:\])?[。.!！]?""")
    fun mechanical(author: String, text: String): Boolean {
        if (author == "tool_result") {
            // DailyMemoryOutcomeFeed emits this envelope independently of the chat.
            // Keep a declared decision or intention in the review path.
            val row = try { JSONObject(text) } catch (_: org.json.JSONException) { return false }
            val id = row.optString("action_id")
            return id.isNotBlank() && row.optJSONObject("receipt_locator")?.optString("id") == id &&
                row.opt("success") is Boolean && row.has("decision") && row.isNull("decision") &&
                row.optJSONArray("intention_refs")?.length() == 0 &&
                row.keys().asSequence().all { it in outcomeFields }
        }
        if (author !in setOf("ai", "assistant")) return false
        val body = text.trim()
        if (receipt.matches(body)) return true
        if (!body.startsWith("{") || !body.endsWith("}")) return false
        val row = try { JSONObject(body) } catch (_: org.json.JSONException) { return false }
        return (row.has("frame_id") && (row.has("changes") || row.has("observations") || row.has("reports"))) ||
            (row.has("tool_name") && row.has("success") && row.has("result")) ||
            (row.has("retry_key") && row.has("stop_repair"))
    }

    private val outcomeFields = setOf("action_id", "version", "tool", "status", "success", "decision",
        "intention_refs", "receipt_locator", "meaning")

    fun read(text: String, start: Int, saved: String, end: Boolean): Result {
        val state = if (saved.isBlank()) JSONObject() else JSONObject(saved)
        var root = state.optString("root")
        var depth = state.optInt("depth")
        var mode = state.optString("mode", "text")
        var token = state.optString("token")
        var tokenStart = state.optInt("token_start", start)
        var name = state.optString("name")
        var closing = state.optBoolean("closing")
        var quote = state.optString("quote")
        var slash = state.optBoolean("slash")
        val spans = mutableListOf<Span>()
        val run = StringBuilder()
        var runStart = start
        fun emit(value: String, at: Int) {
            if (root.isNotEmpty()) return
            if (run.isEmpty()) runStart = at
            run.append(value)
        }
        fun flush() {
            if (run.isNotEmpty()) spans.add(Span(runStart, run.toString()))
            run.setLength(0)
        }
        fun finishTag() {
            if (!slash) {
                if (closing && root == name) { depth--; if (depth == 0) root = "" }
                else if (!closing && root.isEmpty()) { root = name; depth = 1 }
                else if (!closing && root == name) { require(depth < 32) { "来源标记嵌套过深，保留原文待检查" }; depth++ }
            }
            mode = "text"; name = ""; quote = ""; slash = false
        }
        var index = 0
        var consumed = 0
        while (index < text.length && spans.size < 12) {
            val code = text.codePointAt(index)
            val value = String(Character.toChars(code))
            val at = start + consumed
            when (mode) {
                "text" -> if (code == '<'.code) {
                    flush(); token = "<"; tokenStart = at; mode = "name"
                } else emit(value, at)
                "name" -> {
                    val isName = code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code ||
                        code in '0'.code..'9'.code || code == '_'.code
                    if ((isName || (token == "<" && value == "/")) && token.length < 80) token += value
                    else {
                        closing = token.startsWith("</")
                        name = token.removePrefix("<").removePrefix("/").lowercase()
                        if (hidden(name) && (value.isBlank() || value == "/" || value == ">")) {
                            mode = "attributes"; quote = ""; slash = value == "/"
                            if (value == ">") finishTag()
                        } else if (value == "<") {
                            // Malformed literal '<x<attachment>' must not hide a
                            // real host boundary from the next parser iteration.
                            emit(token, tokenStart); flush()
                            token = "<"; tokenStart = at; mode = "name"; name = ""
                        } else {
                            emit(token + value, tokenStart); mode = "text"; name = ""
                        }
                        if (!(mode == "name" && value == "<")) token = ""
                    }
                }
                "attributes" -> {
                    if (quote.isNotEmpty()) { if (quote == value) quote = "" }
                    else if (value == "\"" || value == "'") quote = value
                    else if (value == ">") finishTag()
                    else if (value.isNotBlank()) slash = value == "/"
                }
                else -> error("无法识别来源过滤进度")
            }
            index += Character.charCount(code); consumed++
        }
        if (end && index == text.length && mode == "name") {
            // An unfinished protocol prefix remains excluded, while ordinary '<'
            // prose stays literal. Raw chat remains available for every case.
            val candidate = token.removePrefix("<").removePrefix("/").lowercase()
            if (!hidden(candidate)) emit(token, tokenStart)
            token = ""; mode = "text"
        }
        flush()
        return Result(spans, consumed, JSONObject().put("root", root).put("depth", depth).put("mode", mode)
            .put("token", token).put("token_start", tokenStart).put("name", name).put("closing", closing)
            .put("quote", quote).put("slash", slash).toString())
    }
}
