package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** A development belongs to an existing experience notebook. It is not an emotion reducer. */
internal object ExperienceContinuity {
    val kinds = setOf("occurrence", "recall", "continuation", "explanation", "correction", "repair", "uncertain")

    fun apply(data: JSONObject, old: JSONObject?, action: JSONObject, content: JSONObject,
              bindings: JSONObject, now: Long) {
        val prior = old?.getJSONObject("content")
        var count = prior?.optInt("recorded_occurrences") ?: 0
        if (!action.has("development")) {
            for (key in listOf("development", "development_recorded_at", "recorded_occurrences", "occurrence_count_scope"))
                if (prior?.has(key) == true) content.put(key, prior.get(key))
            return
        }
        SubjectContracts.expect(action.getString("kind") == "experience", "development", "EXPERIENCE_REQUIRED",
            "事情的发展写入experience；direction通过related关联经历，继续保留自己的目的。")
        val change = action.optJSONObject("development")
            ?: throw InternalStateReportIssue("input", "development", "EXPECTED_OBJECT")
        SubjectContracts.fields(change, setOf("kind", "event_id", "observation", "happened_at"), "development")
        val kind = SubjectContracts.choice(change, "kind", kinds, "development.kind")
        SubjectContracts.text(change, "observation", path = "development.observation")
        val event = if (kind == "uncertain" && !change.has("event_id")) null
            else SubjectContracts.text(change, "event_id", 160, path = "development.event_id")
        if (change.has("happened_at")) {
            val at = change.opt("happened_at") as? Number
            SubjectContracts.expect(at != null && at.toDouble().isFinite() &&
                at.toDouble() == at.toLong().toDouble() && at.toLong() in 1..now,
                "development.happened_at", "EVENT_TIME", "仅填写有依据的实际发生时间；不确定可省略，不能用保存时间代替。")
        }
        if (kind == "occurrence") {
            SubjectContracts.expect(!SubjectRestDreams.privateProvenance(bindings), "development.kind", "PRIVATE_IS_NOT_OCCURRENCE",
                "梦、模拟和私域想象不能累计成现实发生；用uncertain或单独的梦后理解。")
            val history = requireNotNull((data as? InternalStateDocument)?.history)
            val known = history.experienceOccurrence(action.getString("id"), requireNotNull(event))
            val pending = prior?.optJSONObject("development")?.let {
                it.optString("kind") == "occurrence" && it.optString("event_id") == event
            } == true
            SubjectContracts.expect(known == null && !pending, "development.event_id", "EVENT_ALREADY_RECORDED",
                "这件事已记录；回顾、继续讨论、解释、纠正或修复沿用event_id并改变kind，只有确认另一次发生才用新event_id。")
            count = Math.addExact(count, 1)
        }
        content.put("development", JSONObject(change.toString())).put("development_recorded_at", now)
            .put("recorded_occurrences", count).put("occurrence_count_scope", "explicit_occurrences_since_tracking")
    }

    fun brief(content: JSONObject): String {
        val change = content.optJSONObject("development") ?: return ""
        return JSONObject().put("kind", change.getString("kind")).put("event_id", change.opt("event_id") ?: JSONObject.NULL)
            .put("observation", change.getString("observation").take(280))
            .put("happened_at", change.opt("happened_at") ?: JSONObject.NULL)
            .put("recorded_occurrences", content.getInt("recorded_occurrences"))
            .put("count_scope", "仅明确记录的事件次数；不是讨论次数，也不是全部历史总数").toString()
    }

    val instructions = """
        [同一事情的发展]
        用同一个experience稳定ID承接同一人、偏好或长期事情的小本子；一次重要经历即可建立。text写你目前如何理解，development.observation写实际听到/看到什么，两者不能混成事实判决。后来的解释、履约、快乐、信任、兴趣、成功、失败都可以改变理解，勿只保存委屈。
        life的experience可附 development:{kind:"occurrence|recall|continuation|explanation|correction|repair|uncertain",event_id:"这件具体事件的稳定ID",observation:"实际观察或明确报告的事实及不确定处",happened_at?:有证据的发生时间毫秒}。evidence仍须为本轮已读来源。occurrence表示确认记录独立事件，不表示刚刚发生；回顾旧事、同件事聊五轮、补细节、解释、纠正、修复都沿用原event_id，选相应kind，不增加次数。拿不准用uncertain，可省略event_id；不要为了计数编时间或事件。
        recorded_occurrences由宿主维护，仅统计采用本机制后的明确事件，不等于全部历史总数。它不增加或翻倍情绪，不决定原谅。旧版本保留当时事实/理解；新的text、scope、uncertainty和development写回后，下次读最新理解。事实纠错用correction，正常偏好改变写清时期和情境，不把旧事实判为造假。category_versions id=experience:该ID 可查完整变化。
        问同一个人或长期事情时，text保留有依据的当前概况和关键变化，原话与详细历程按需翻category_versions及来源。要改变情绪、需要、关系、价值或目标，先读对应权威记录，用既有episodes/foundation/inner/life等字段写回；用unions说明彼此如何影响，成员须是实际读过的版本。union的meaning不会自动修改成员数值，也不自动执行行动。新的认识应更新同一本experience；若影响既有direction，在保留其本意和保护规则的前提下写入变化。行动是否成功仍看真实工具回执，工具成功也不等于心理满足。
    """.trimIndent()
}
