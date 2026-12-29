package com.ai.assistance.operit.data.stats

import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject

/** The user message, answer and any split bubbles share the same turn. A
 * regenerated variant gets its own sentAt. Never include prompts or tool data. */
internal object ChatUsageReceipt {
    fun key(chat: String, sentAt: Long, input: Long, output: Long, cache: Long): String {
        val id = "$chat:$sentAt:$input:$output:$cache".encodeUtf8().sha256().hex()
        return "turn-usage-v1-$id"
    }

    fun encode(usage: ChatTurnUsage): String = JSONArray().apply {
        for (step in usage.steps) {
            put(JSONArray().put(step.input).put(step.output)
                .put(step.read ?: JSONObject.NULL).put(step.write ?: JSONObject.NULL)
                .put(step.reportedInput).put(step.reportedOutput).put(step.repair)
                .put(step.usageReceived).put(step.toolInput ?: JSONObject.NULL)
                .put(step.oneHourWrite ?: JSONObject.NULL)
                .apply { step.unsplitTotal?.let { put(it) } })
        }
    }.toString()

    fun decode(raw: String, input: Long, output: Long, cache: Long): ChatTurnUsage? {
        return try {
            val rows = JSONArray(raw)
            if (rows.length() == 0) return null
            val steps = List(rows.length()) { index ->
                val row = rows.getJSONArray(index)
                require(row.length() in 10..11)
                val step = ChatUsageStep(
                    row.count(0), row.count(1),
                    if (row.isNull(2)) null else row.count(2),
                    if (row.isNull(3)) null else row.count(3),
                    row.get(4) as Boolean, row.get(5) as Boolean, row.get(6) as Boolean,
                    row.get(7) as Boolean,
                    if (row.isNull(8)) null else row.count(8),
                    if (row.isNull(9)) null else row.count(9),
                    if (row.length() == 11) row.count(10) else null,
                )
                step.unsplitTotal?.let { total ->
                    require(step.usageReceived && !(step.reportedInput && step.reportedOutput))
                    require(total >= step.input && total - step.input >= step.output)
                }
                require(step.read == null || step.read <= step.input)
                require(step.toolInput == null || !step.reportedInput ||
                    step.toolInput <= step.input - (step.read ?: 0L))
                require(step.oneHourWrite == null || (step.write != null && step.oneHourWrite <= step.write))
                require(step.usageReceived || (step.read == null && step.write == null &&
                    step.toolInput == null && !step.reportedInput && !step.reportedOutput))
                step
            }
            ChatTurnUsage(steps).takeIf {
                it.input == input && it.output == output && it.messageCache == cache
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun JSONArray.count(index: Int): Long {
        val value = get(index)
        require(value is Int || value is Long)
        return value.toString().toLong().also { require(it >= 0) }
    }
}
