package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** A development belongs to an existing experience notebook. It is not an emotion reducer. */
internal object ExperienceContinuity {
    val kinds = setOf("occurrence", "recall", "continuation", "explanation", "correction", "repair", "uncertain")

    fun messageKey(input: JSONObject?): String? {
        if (input == null || input.optString("source") != "user_message") return null
        val at = when {
            input.has("message_source_at") -> input.getLong("message_source_at")
            input.has("contact_at") -> input.getLong("contact_at")
            else -> return null
        }
        return "chat:${input.getString("chat")}:$at"
    }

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
        SubjectContracts.fields(change, setOf("kind", "event_id", "observation", "happened_at", "source_anchor", "bearing"), "development")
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
            val anchor = change.optJSONObject("source_anchor")
            val anchorRef = anchor?.let {
                SubjectContracts.fields(it, setOf("evidence", "quote"), "development.source_anchor")
                SubjectContracts.text(it, "evidence", 250, path = "development.source_anchor.evidence")
            }
            if (anchorRef != null) SubjectContracts.expect(bindings.has(anchorRef), "development.source_anchor.evidence",
                "SOURCE_NOT_DELIVERED", "锚点须是本次evidence中实际读过的来源。")
            val sourceRefs = if (anchorRef != null) listOf(anchorRef) else bindings.keys().asSequence().filter { ref ->
                val b = bindings.getJSONObject(ref)
                b.optString("source") in setOf("user_message", "group_context") || b.optString("type") in setOf("saved_chat_excerpt", "actual_operation")
            }.toList()
            SubjectContracts.expect(sourceRefs.isNotEmpty(), "development", "OCCURRENCE_SOURCE_REQUIRED",
                "确认事件需具体原消息或实际操作来源；标题、既有理解和梦不能代替。拿不准用uncertain。")
            val identities = sourceRefs.map { ref ->
                val b = bindings.getJSONObject(ref)
                SubjectContracts.expect(b.optString("source") in setOf("user_message", "group_context") ||
                    b.optString("type") in setOf("saved_chat_excerpt", "actual_operation"), "development.source_anchor",
                    "OCCURRENCE_SOURCE_REQUIRED", "需要具体原消息或实际操作来源，既有理解不能代替发生证据。")
                val snapshot = b.optJSONObject("snapshot")
                val input = if (snapshot == null) InternalStateEngine.rows(data, "events")
                    .firstOrNull { it.getString("id") == ref } else null
                val sourceText = snapshot?.optString("text") ?: input?.optString("detail").orEmpty()
                val quote = anchor?.let { SubjectContracts.text(it, "quote", 1000, path = "development.source_anchor.quote") }
                if (quote != null) SubjectContracts.expect(sourceText.contains(quote), "development.source_anchor.quote",
                    "QUOTE_NOT_IN_SOURCE", "锚点必须逐字存在于实际读到的原文；不能改写后伪装原话。")
                val locator = snapshot?.optJSONObject("locator")
                val identity = when {
                    locator != null && locator.has("chat_id") && snapshot?.has("at") == true ->
                        "chat:${locator.getString("chat_id")}:${snapshot.getLong("at")}"
                    else -> messageKey(input) ?: b.getString("hash")
                }
                identity + ":" + (quote ?: "whole_source")
            }.distinct().sorted()
            val fingerprint = InnerStructure.hash(identities.joinToString("\n"))
            val inThisCommit = data.optJSONObject("category_commit")?.optJSONArray("rows")?.let { rows ->
                (0 until rows.length()).map { rows.getJSONObject(it) }.firstOrNull {
                    it.optString("storage_kind") == "experience" && it.getJSONObject("content").optString("event_fingerprint") == fingerprint
                }
            }
            SubjectContracts.expect(history.experienceSource(fingerprint) == null && inThisCommit == null,
                "development.source_anchor", "EVENT_SOURCE_ALREADY_RECORDED",
                "同一具体来源事件已被记录；换event_id或experience.id不能再计一次。继续讨论沿用旧记录；同条消息的另一件事用不同的准确原文锚点。")
            content.put("event_fingerprint", fingerprint)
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
        occurrence由宿主核对实际来源身份，不能换event_id或小本子ID重复记同一来源。若一条消息明确包含多件不同的事，给development.source_anchor:{evidence:"本轮已读来源ID",quote:"该事件对应的逐字原文"}分别定位。省略锚点表示整条原消息是一个事件；来源不明时用uncertain。新的消息回顾旧事件仍是recall，不因消息时间新就当成新发生。
        同一人、偏好或长期事情沿用experience稳定ID，一次重要经历即可建立。development.observation分清谁说了什么、我亲历了什么，引文只用可核对的原话。感受用第一人称，如“我当时很期待”，可通过episodes保留当时感受和未解决状态。text写我现在的理解，后来明白的不要倒填为当时的想法。话题转移、沉默、开心或表达平静都不自动消解未解决的事。
        已核实的情境可加cues:["局部别称","场景线索"]，最多6项每项32字符，省略保留，[]撤回。昵称只是检索候选，核实对象、语境、时间与反例再决定是否相关。玩笑、被支持、一起吃饭等也能联想，不把词绑定固定情绪或自动认作同类。
        明确承诺或实际分享可自选跟进。每件事沿用自己的experience.id，scope写涉及谁和什么物品或约定，purpose可留我为何想分享，没等回应也可只记初衷。首次随已核实的occurrence写follow_up:{kind:"share|promise",state:"waiting|released"}，以后只改state，省略保持。waiting在等，released不再等，都不预约、不要求追问。要改成received须读到该事之后的用户回应，development用原event_id及continuation/explanation/repair/correction，附source_anchor:{evidence:"本轮evidence中的用户事件或用户所写saved_chat_excerpt",quote:"明确回应的逐字原话"}。收到回复不等于对方喜欢、已经履约或事情解决；错归用correction更正。无回复、无关话题或发送回执不算反馈。表可带details={follow_up:"waiting"}或received/released。
        life的experience可附 development:{kind:"occurrence|recall|continuation|explanation|correction|repair|uncertain",event_id:"这件具体事件的稳定ID",observation:"实际观察或明确报告的事实及不确定处",happened_at?:有证据的发生时间毫秒}。evidence仍须为本轮已读来源。occurrence表示确认记录独立事件，不表示刚刚发生；回顾旧事、同件事聊五轮、补细节、解释、纠正、修复都沿用原event_id，选相应kind，不增加次数。拿不准用uncertain，可省略event_id；不要为了计数编时间或事件。
        recorded_occurrences由宿主维护，仅统计采用本机制后的明确事件，不等于全部历史总数。它不增加或翻倍情绪，不决定原谅。旧版本保留当时事实/理解；新的text、scope、uncertainty和development写回后，下次读最新理解。事实纠错用correction，正常偏好改变写清时期和情境，不把旧事实判为造假。category_versions id=experience:该ID 可查完整变化。
        问同一个人或长期事情时，text保留有依据的当前概况和关键变化，原话与详细历程按需翻category_versions及来源。要改变情绪、需要、关系、价值或目标，先读对应权威记录，用既有episodes/foundation/inner/life等字段写回；用unions说明彼此如何影响，成员须是实际读过的版本。union的meaning不会自动修改成员数值，也不自动执行行动。新的认识应更新同一本experience；若影响既有direction，在保留其本意和保护规则的前提下写入变化。行动是否成功仍看真实工具回执，工具成功也不等于心理满足。
    """.trimIndent()
}
