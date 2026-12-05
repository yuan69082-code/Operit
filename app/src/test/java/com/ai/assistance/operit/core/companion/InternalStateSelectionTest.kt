package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InternalStateSelectionTest {
    @Test fun selectionDoesNotSerializeUnrelatedDocumentHistoryOrInstantiateSourceDimensions() {
        val unrelatedHistory = object : JSONObject() {
            override fun toString(): String = error("Selection serialized unrelated history")
        }
        val data = JSONObject().put("definitions", JSONArray().put(definition("missing")))
            .put("unrelated_history", unrelatedHistory)

        val selected = InternalStateSelection.select(data, "chat", 100, "", emptyList(), emptyList())

        assertEquals("missing", selected.payload.getJSONArray("state_catalog").getJSONObject(0).getString("id"))
        assertFalse(data.has("instances"))
        assertSame(unrelatedHistory, data.getJSONObject("unrelated_history"))
    }

    @Test fun budgetCountsEscapedDetailsAndReplacedSelectionReasonsExactly() {
        val oldReasons = listOf<Any?>(null, "旧的\"理由\"\n", JSONObject.NULL,
            JSONObject().put("nested", "旧值").put("number", -0.0))
        oldReasons.forEach { prior ->
            val thought = JSONObject().put("id", "one").put("state", "sink").put("surface_at", 0)
                .put("updated", 1).put("text", "回顾中文和English，\"引号\"、\\反斜杠与\n换行")
                .put("numbers", JSONArray().put(-0.0).put(1.0).put(0.1f).put(1e30).put(1e-30))
            if (prior != null) thought.put("selection_reason", prior)
            val before = thought.toString()
            val expected = JSONObject(before).put("selection_reason", "ROTATION").toString().length
            val selected = InternalStateSelection.select(JSONObject(), "chat", 100, "", emptyList(), listOf(thought),
                detailCharacters = expected)
            assertEquals(listOf("thought:one"), selected.selectedIds)
            assertEquals(expected, selected.payload.getJSONObject("selection").getInt("selected_record_characters"))
            assertEquals(expected, selected.payload.getJSONArray("thoughts").getJSONObject(0).toString().length)
            assertEquals(JSONObject(before).toString().length, selected.decisions.getJSONObject(0).getInt("characters"))
            assertEquals(before, thought.toString())
            val tooSmall = InternalStateSelection.select(JSONObject(), "chat", 100, "", emptyList(), listOf(thought),
                detailCharacters = expected - 1)
            assertTrue(tooSmall.selectedIds.isEmpty())
        }
    }

    @Test fun selectedDetailsRemainDetachedFromStoredNestedRecords() {
        val thought = JSONObject().put("id", "one").put("state", "sink").put("surface_at", 0)
            .put("updated", 1).put("text", "尚未完成的事情")
            .put("extra", JSONObject().put("notes", JSONArray().put("原始记录")))
        val selected = InternalStateSelection.select(JSONObject(), "chat", 100, "", emptyList(), listOf(thought))
        selected.payload.getJSONArray("thoughts").getJSONObject(0).getJSONObject("extra")
            .getJSONArray("notes").put("调用方改动")
        assertEquals(1, thought.getJSONObject("extra").getJSONArray("notes").length())
        assertFalse(thought.has("selection_reason"))
    }

    @Test fun mappedDriveHasOnePromptAddressWithoutChangingItsRuleOrValue() {
        val mapped = definition("intimacy").put("kind", "drive")
        mapped.put("effects", JSONArray().put(JSONObject().put("action", "explore").put("weight", 2.0).put("cue", "existing interest")))
        val custom = definition("unwilling_rollback").put("kind", "psychology")
        val data = JSONObject().put("definitions", JSONArray().put(mapped).put(custom))
        InternalStateEngine.snapshot(data, "chat", 100)
        InternalStateEngine.instance(data, mapped, "chat", 100).put("value", 90.0)
        InnerFoundations.install(data, 100)
        val before = data.toString()
        val candidate = JSONObject().put("id", "explore").put("action", "explore")
        val expected = InternalStateEngine.rank(InternalStateEngine.snapshot(data, "chat", 100), listOf(candidate)).single()
        val selected = InternalStateSelection.select(data, "chat", 100, "", listOf(candidate), emptyList())
        assertEquals(expected.getDouble("score"), selected.payload.getJSONArray("candidates").getJSONObject(0).getDouble("score"), 0.00001)
        val catalog = selected.payload.getJSONArray("state_catalog")
        assertEquals(1, catalog.length())
        assertEquals("unwilling_rollback", catalog.getJSONObject(0).getString("id"))
        assertFalse(selected.payload.getJSONArray("states").toString().contains("\"id\":\"intimacy\""))
        assertEquals(before, data.toString())
        assertEquals("intimacy", InnerFoundations.member(data, "foundation:drive:intimacy", 100)
            .getJSONObject("inherited_rule").getString("id"))
    }

    @Test fun catalogueDeclaresOnlyModelReportableConditionsEvenWithoutDetails() {
        fun rule(condition: String) = JSONObject().put("condition", condition)
            .put("reason", "private rule reason").put("interval_minutes", 10).put("amount", 1)
        val definition = definition("timed").put("time_rules", JSONObject()
            .put("increase", rule("custom")).put("decrease", rule("always")).put("floor", 0))
        val data = JSONObject().put("definitions", JSONArray().put(definition))
        val selection = InternalStateSelection.select(data, "chat", 100, "", emptyList(), emptyList(), detailCharacters = 0)
        val identity = selection.payload.getJSONArray("state_catalog").getJSONObject(0)
        assertEquals("[\"increase\"]", identity.getJSONArray("reportable_time_conditions").toString())
        assertFalse(identity.toString().contains("private rule reason"))
        assertThrows(IllegalArgumentException::class.java) {
            InternalStateTimeRules.validateConditions(definition, JSONObject().put("decrease", false))
        }
    }

    private fun definition(id: String) = JSONObject()
        .put("id", id).put("name", "自己定义的$id").put("description", "保留原来的具体含义")
        .put("min", 0).put("max", 100).put("baseline", 50).put("maxDelta", 20).put("halfLifeHours", 17)
        .put("scope", "global").put("private", true).put("share", false).put("participates", true)
        .put("triggers", JSONArray()).put("effects", JSONArray()).put("active", true).put("version", 3)

    private fun todo(id: String, title: String = "待办$id", updated: Long = 0) = JSONObject()
        .put("id", id).put("action", "todo").put("title", title).put("next", "独立保存的下一步")
        .put("status", "open").put("available", true).put("updated", updated)

    @Test fun entireCatalogueSurvivesZeroDetailBudgetWithoutReclassifyingOrChangingStoredRules() {
        val definitions = (0 until 48).map { definition("d$it") }
        val data = JSONObject().put("definitions", JSONArray(definitions)).put("selection_cursor", 12)
        val before = data.toString()

        val selected = InternalStateSelection.select(data, "chat", 100, "当前输入", emptyList(), emptyList(), detailCharacters = 0)

        assertEquals(before, data.toString())
        assertEquals(48, selected.payload.getJSONArray("state_catalog").length())
        assertTrue(selected.selectedIds.isEmpty())
        assertEquals(12L, selected.nextCursor)
        val identity = selected.payload.getJSONArray("state_catalog").getJSONObject(0)
        assertEquals("unclassified", identity.getString("kind"))
        assertEquals("undefined", identity.getString("time_rules_status"))
        assertEquals(3, identity.getInt("version"))
        assertTrue(identity.getBoolean("private"))
        assertFalse(identity.getBoolean("share"))
        assertTrue(identity.getBoolean("participates"))
        assertEquals(17, definitions.first().getInt("halfLifeHours"))
        assertFalse(definitions.first().has("kind"))
        assertFalse(data.has("instances"))
    }

    @Test fun aRecordOnlyPrivateStateKeepsItsGatesWithoutAnyDetailedRecord() {
        val definition = definition("record_only").put("participates", false).put("share", true)
        val selected = InternalStateSelection.select(JSONObject().put("definitions", JSONArray().put(definition)),
            "chat", 100, "", emptyList(), emptyList(), detailCharacters = 0)
        val identity = selected.payload.getJSONArray("state_catalog").getJSONObject(0)
        assertTrue(identity.getBoolean("private"))
        assertTrue(identity.getBoolean("share"))
        assertFalse(identity.getBoolean("participates"))
        assertTrue(selected.selectedIds.isEmpty())
    }

    @Test fun relevantOldTodoIsFoundBeforeBudgetingInsteadOfBeingDroppedByANewestThirtyTwoLimit() {
        val candidates = (0 until 50).map { todo("t%02d".format(it), updated = 1000L + it) } +
            todo("z_old", "黄昏潮汐的长期问题", updated = 1)
        val selected = InternalStateSelection.select(JSONObject(), "chat", 2000,
            "我想继续黄昏潮汐这个问题", candidates, emptyList(), detailCharacters = 700)

        assertTrue("candidate:todo:z_old" in selected.selectedIds)
        assertEquals(candidates.size, selected.payload.getJSONObject("selection").getInt("candidate_count"))
        assertTrue(selected.payload.getJSONObject("selection").getInt("selected_record_characters") <= 700)
    }

    @Test fun rotationGivesNeglectedCandidatesAnOpportunityEvenWhenTheSameInputRemainsRelevant() {
        val data = JSONObject()
        val candidates = (0 until 12).map { todo("t%02d".format(it), "相同长度事项") }
        val ranked = InternalStateEngine.rank(emptyList(), listOf(candidates.first())).single()
        val oneRecordBudget = JSONObject(ranked.toString()).put("selection_reason", "ROTATION").toString().length
        val seen = mutableSetOf<String>()

        repeat(candidates.size) {
            val selected = InternalStateSelection.select(data, "chat", 100, "一直关注t00", candidates, emptyList(),
                detailCharacters = oneRecordBudget)
            assertEquals(1, selected.selectedIds.size)
            seen += selected.selectedIds
            // Only the actual-send host path persists this cursor; select itself stays pure.
            data.put("selection_cursor", selected.nextCursor)
        }
        assertEquals(candidates.map { "candidate:todo:${it.getString("id")}" }.toSet(), seen)
    }

    @Test fun anOversizedCausalRecordIsOmittedWholeAndItsIdentityStillExists() {
        val reason = "完整前因：" + "未解决的具体经过。".repeat(180) + "因此我仍然在意这个后果。"
        val data = JSONObject().put("definitions", JSONArray().put(definition("unfinished")))
            .put("instances", JSONArray().put(JSONObject().put("dimension", "unfinished").put("scope", "global")
                .put("value", 65).put("at", 10).put("since", 10).put("reason", reason)
                .put("unresolved", true).put("experience_at", 10)))
        val before = data.toString()
        val small = InternalStateSelection.select(data, "chat", 20, "未解决", emptyList(), emptyList(), detailCharacters = 300)

        assertEquals(before, data.toString())
        assertEquals(0, small.payload.getJSONArray("states").length())
        assertEquals("unfinished", small.payload.getJSONArray("state_catalog").getJSONObject(0).getString("id"))
        val decision = InternalStateEngine.rows(JSONObject().put("rows", small.decisions), "rows").single()
        assertEquals("DETAIL_EXCEEDS_BUDGET", decision.getString("reason"))
        assertFalse(small.payload.toString().contains("完整前因"))

        val enough = InternalStateSelection.select(data, "chat", 20, "未解决", emptyList(), emptyList(), detailCharacters = 5000)
        assertEquals(reason, enough.payload.getJSONArray("states").getJSONObject(0).getString("reason"))
    }

    @Test fun currentInputWithNoNumericChangeStillProvidesARealReportSource() {
        val data = JSONObject()
        InternalStateEngine.event(data, "input-one", "user_message", "chat", "本轮原话", 100, applyTriggers = false)
        assertEquals(0, InternalStateEngine.rows(data, "events").single().getJSONArray("changes").length())
        val before = data.toString()

        val selected = InternalStateSelection.select(data, "chat", 100, "本轮原话", emptyList(), emptyList(),
            currentEventId = "input-one", detailCharacters = 0)

        assertEquals(setOf("input-one"), selected.eventIds)
        assertEquals(before, data.toString())
        assertTrue(selected.selectedIds.isEmpty())
    }

    @Test fun sourceIdsMustExistAndCannotComeFromTheFuture() {
        val data = JSONObject()
        InternalStateEngine.event(data, "later", "wake", "chat", "稍后的实际唤醒", 200, applyTriggers = false)
        assertThrows(IllegalArgumentException::class.java) {
            InternalStateSelection.select(data, "chat", 100, "当前输入", emptyList(), emptyList(), currentEventId = "later")
        }
        assertThrows(IllegalArgumentException::class.java) {
            InternalStateSelection.select(data, "chat", 100, "当前输入", emptyList(), emptyList(), currentEventId = "invented")
        }
    }

    @Test fun differentObjectsKeepSeparateIdentitiesEvenWithTheSameDisplayName() {
        val first = definition("toward_a").put("name", "在意").put("object_ref", "person:a")
        val second = definition("toward_b").put("name", "在意").put("object_ref", "person:b")
        val selected = InternalStateSelection.select(JSONObject().put("definitions", JSONArray().put(first).put(second)),
            "chat", 100, "person:b", emptyList(), emptyList(), detailCharacters = 0)
        val catalogue = InternalStateEngine.rows(selected.payload, "state_catalog")
        assertEquals(setOf("toward_a", "toward_b"), catalogue.map { it.getString("id") }.toSet())
        assertEquals(setOf("person:a", "person:b"), catalogue.map { it.getString("object_ref") }.toSet())
    }

    @Test fun catalogueObjectRetainsItsPrivateOriginAfterTheCurrentDefinitionBecomesPublic() {
        val original = definition("toward_a").put("version", 1).put("object_ref", "person:a")
        val current = JSONObject(original.toString()).put("version", 2).put("private", false).put("share", true)
        val data = JSONObject().put("definitions", JSONArray().put(current))
            .put("versions", JSONArray().put(JSONObject().put("dimension", "toward_a").put("version", 1).put("after", original)))
            .put("instances", JSONArray().put(JSONObject().put("dimension", "toward_a").put("scope", "global")
                .put("value", 50).put("at", 0).put("since", 0).put("object_ref", "person:a")
                .put("semantic_versions", JSONObject().put("object_ref", 1))))
        val selected = InternalStateSelection.select(data, "chat", 100, "", emptyList(), emptyList(), detailCharacters = 0)
        val identity = selected.payload.getJSONArray("state_catalog").getJSONObject(0)
        assertFalse(identity.getBoolean("private"))
        val origin = identity.getJSONObject("disclosure").getJSONObject("fields").getJSONObject("object_ref")
        assertTrue(origin.getBoolean("private"))
        assertFalse(origin.getBoolean("share"))
        assertEquals(1, origin.getInt("origin_version"))
        assertTrue(selected.selectedIds.isEmpty())
    }

    @Test fun directlyRelatedSunkenThoughtCanReturnWithoutRevivingDroppedThoughts() {
        val thoughts = listOf(
            JSONObject().put("id", "related").put("text", "潮汐现象的问题").put("state", "sink").put("surface_at", 10000).put("updated", 1),
            JSONObject().put("id", "dropped").put("text", "潮汐现象的问题").put("state", "drop").put("updated", 1),
            JSONObject().put("id", "not_due").put("text", "暂时沉下的其他问题").put("state", "sink").put("surface_at", 10000).put("updated", 1),
        )
        val before = JSONArray(thoughts).toString()
        val selected = InternalStateSelection.select(JSONObject(), "chat", 100, "潮汐现象", emptyList(), thoughts)
        assertEquals(listOf("related"), InternalStateEngine.rows(selected.payload, "thoughts").map { it.getString("id") })
        assertEquals(before, JSONArray(thoughts).toString())
    }

    @Test fun userEditAndPublishedModelHistoryKeepTheirOriginsInTheNextRequest() {
        val definition = definition("missing").put("private", false).put("share", true)
        val data = JSONObject().put("definitions", JSONArray().put(definition))
        val state = InternalStateEngine.instance(data, definition, "chat", 100)
            .put("value", 60).put("reason", "用户填写的原因").put("experience_at", 100)
            .put("experience_source", "user_edit").put("experience_event_id", "user_edit:one")
            .put("semantic_versions", JSONObject().put("reason", 3).put("experience_at", 3)
                .put("experience_source", 3).put("experience_event_id", 3))
        val old = JSONObject().put("dimension", "missing").put("scope", "global").put("version", 3)
            .put("frame_id", "old-frame").put("at", 50).put("reason", "先前的模型报告").put("value", 50)
            .put("field_versions", JSONObject().put("reason", 3))
        val manual = JSONObject().put("dimension", "missing").put("scope", "global").put("version", 3)
            .put("source", "user_edit").put("event_id", "user_edit:one").put("at", 100)
            .put("reason", state.getString("reason")).put("value", 60)
            .put("evidence", JSONArray().put("user_edit:one"))
            .put("field_versions", JSONObject().put("reason", 3))
        data.put("experiences", JSONArray().put(old).put(manual))
        InternalStateEngine.record(data, "user_edit:one", "user_edit", "chat", "用户修改状态", JSONArray()
            .put(JSONObject().put("dimension", "missing").put("scope", "global").put("version", 3)
                .put("before", 50).put("after", 60).put("from_at", 50)), 100)
        val before = data.toString()

        val selected = InternalStateSelection.select(data, "chat", 100, "查看状态", emptyList(), emptyList(),
            detailCharacters = 20000)
        val experiences = InternalStateEngine.rows(selected.payload, "experiences")
            .associateBy { InternalStateEngine.experienceEventId(it) }

        assertEquals(before, data.toString())
        assertEquals(setOf("state_report:old-frame", "user_edit:one"), experiences.keys)
        assertFalse(experiences.getValue("state_report:old-frame").getBoolean("current_experience"))
        assertTrue(experiences.getValue("user_edit:one").getBoolean("current_experience"))
        assertFalse(experiences.getValue("user_edit:one").has("frame_id"))
        assertEquals("user_edit", experiences.getValue("user_edit:one").getString("source"))
        assertEquals("用户填写的原因", experiences.getValue("user_edit:one").getString("reason"))
        assertTrue("user_edit:one" in selected.eventIds)
        val current = InternalStateEngine.rows(selected.payload, "states").single()
        assertEquals("user_edit", current.getString("experience_source"))
        assertEquals(60.0, current.getDouble("value"), 0.0)
    }

    @Test fun publishedFrameOnlyExperienceRemainsRecognizedAsCurrent() {
        val definition = definition("missing")
        val data = JSONObject().put("definitions", JSONArray().put(definition))
        InternalStateEngine.instance(data, definition, "chat", 100)
            .put("report_frame_id", "published-frame").put("experience_at", 100)
        data.put("experiences", JSONArray().put(JSONObject().put("dimension", "missing")
            .put("scope", "global").put("version", 3).put("frame_id", "published-frame")
            .put("at", 100).put("value", 50).put("reason", "原来保存的报告")))

        val selected = InternalStateSelection.select(data, "chat", 100, "", emptyList(), emptyList(),
            detailCharacters = 20000)

        val experience = InternalStateEngine.rows(selected.payload, "experiences").single()
        assertTrue(experience.getBoolean("current_experience"))
        assertEquals("published-frame", experience.getString("frame_id"))
        assertFalse(experience.has("event_id"))
    }
}
