package com.ai.assistance.operit.core.memory

import org.json.JSONArray
import org.json.JSONObject

/** A subject-authored comparison is an uncertain interpretation. The original
 * messages remain separate, immutable evidence points in the existing store. */
internal object DailyMemoryReflection {
    const val rules = "本轮只核对新增、修改或明确到期的条目。comparison仅是同窗口相关索引，先用get、story、source查原件与版本，找不同经历和反例。没有新认识就跳过，不另存复述。跨经历有用时再用save，memory.kind=interpretation、state=uncertain，正文写待核实的认识或疑问。附reflection:{type:pattern|question|correction|lesson,check:如何验证或推翻,counterexample?:反例或矛盾,failed_attempt?:失败的尝试,next_time?:下次如何调整}。evidence至少两次独立原话或回执。links各带expected_version；correction须有反例和contradicts关联，lesson须写失败尝试及下次调整。分歧和旧判断保留原件；梦境不作现实证据，醒后理解用原梦模块。回执unchanged时沿用返回的receipt。"

    fun prepare(request: JSONObject, sources: Map<String, JSONObject>, versions: Map<String, Int>): JSONObject {
        if (!request.has("reflection")) return request
        val copy = JSONObject(request.toString())
        val reflection = copy.remove("reflection") as? JSONObject
            ?: throw DailyMemoryContract.Issue("reflection", "需要对象")
        DailyMemoryContract.keys(reflection, setOf("type", "check", "counterexample", "failed_attempt", "next_time"))
        val type = DailyMemoryContract.choice(reflection, "type", setOf("pattern", "question", "correction", "lesson"))
        val memory = copy.getJSONObject("memory")
        require(memory.optString("kind") == "interpretation" && memory.optString("state") == "uncertain") {
            "跨经历的认识须记录为interpretation、uncertain，不能把推测当成事实"
        }
        val points = DailyMemoryContract.points(DailyMemoryContract.array(copy, "evidence", 2), sources)
        val rows = points.map { sources.getValue(it.source) }
        for (field in listOf("actor", "chat")) {
            val identities = rows.map { it.optString(field) }.distinct()
            require(identities.size == 1 && identities.single().isNotBlank()) { "跨经历核对只允许同助手同私聊的来源" }
        }
        val occurrences = rows.map { row ->
            when (row.optString("author")) {
                "user", "ai", "assistant" -> "message:" + row.getLong("message")
                "tool_result" -> {
                    require(row.optString("id").startsWith("outcome:")) { "须使用已登记的工具回执" }
                    "action:" + DailyMemoryContract.text(JSONObject(row.getString("text")), "action_id", 200)
                }
                else -> throw DailyMemoryContract.Issue("evidence", "请用同窗口真实原话或回执，不能用梦境、摘要或推测代替")
            }
        }
        require(occurrences.distinct().size >= 2) { "同一消息分段、重试或改写不能充当两次经历" }
        copy.put("evidence", JSONArray(points.sortedBy { it.id }.map { it.json().apply { remove("point_id") } }))
        val links = if (copy.has("links")) DailyMemoryContract.array(copy, "links", max = 8) else JSONArray()
        var contradiction = false
        for (i in 0 until links.length()) {
            val edge = links.getJSONObject(i)
            val id = DailyMemoryContract.text(edge, "target_uuid", 160)
            val version = DailyMemoryContract.integer(edge, "expected_version", 1, Int.MAX_VALUE.toLong()).toInt()
            require(versions[id] == version) { "相关记忆不存在或版本已变，须用get复核后再提交" }
            if (edge.optString("type") == "contradicts") contradiction = true
            // Keep the historical version visible in the existing relation format.
            edge.remove("expected_version")
            edge.put("description", "核对第${version}版。" + DailyMemoryContract.text(edge, "description", 380))
        }
        if (type == "correction") require(contradiction && reflection.has("counterexample")) {
            "修正须说明反例并用contradicts指向核实过的旧记忆"
        }
        if (type == "lesson") require(reflection.has("failed_attempt") && reflection.has("next_time")) {
            "失败经验须说明先前尝试和下次可做的调整"
        }
        val label = when (type) {
            "question" -> "待核实的疑问"
            "correction" -> "待验证的修正"
            "lesson" -> "待检验的经验"
            else -> "待检验的认识"
        }
        val text = buildString {
            append(label).append("｜").append(DailyMemoryContract.text(memory, "text", 2400))
            for ((key, name) in listOf("counterexample" to "反例或分歧", "check" to "核实方法",
                "failed_attempt" to "失败的尝试", "next_time" to "下次调整")) {
                if (key == "check" || reflection.has(key))
                    append('\n').append(name).append("｜").append(DailyMemoryContract.text(reflection, key, 480))
            }
        }
        require(text.length <= 2400) { "跨经历理解与核实说明合计最多2400字符，请精简，原话仍保留在evidence" }
        memory.put("text", text)
        return copy
    }

    /** Compare only publication content, after the operation's actor and target
     * have been checked. A new reason or order of the same points is not a revision. */
    fun samePublication(a: JSONObject, b: JSONObject): Boolean {
        fun normalized(value: Any?, field: String = ""): String = when (value) {
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + normalized(value.get(it), it)
            }
            is JSONArray -> (0 until value.length()).map { normalized(value.get(it)) }
                .let { if (field in setOf("evidence", "tags", "links", "state_refs")) it.sorted() else it }
                .joinToString(",", "[", "]")
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }
        fun body(row: JSONObject) = normalized(JSONObject(row.toString()).apply {
            remove("operation_id"); remove("reason")
        })
        return body(a) == body(b)
    }
}
