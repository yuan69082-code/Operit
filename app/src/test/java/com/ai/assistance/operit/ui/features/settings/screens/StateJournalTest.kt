package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StateJournalTest {
    private fun episode(id: String, at: Long, intensity: Any = 2) = JSONObject()
        .put("id", id).put("version", 1).put("at", at).put("owner", "A")
        .put("storage_kind", "episode").put("parent", "foundation:sentiment:missing")
        .put("content", JSONObject().put("basis", "recollection").put("status", "unresolved")
            .put("intensity", intensity).put("understanding", "下班路过桥，想起蓝伞。"))

    private fun belief(description: String) = JSONObject().put("id", "trait").put("kind", "谨慎")
        .put("family", "personality").put("description", description).put("status", "active")

    @Test fun timelineUsesActualClockKeepsDifferentVersionsAndDoesNotMutateSource() {
        val old = episode("a", 10)
        val newer = episode("a", 30).put("version", 2)
        val middle = episode("z", 20)
        val prior = old.toString()
        val rows = journalTimeline(listOf(old, newer, middle, old).map { journalEpisode(it, "思念", true) })
        assertEquals(listOf(30L, 20L, 10L), rows.map { it.at })
        assertSame(old, rows.last().row)
        assertEquals(prior, old.toString())
        assertEquals("时间未留存", journalTime(0))
    }

    @Test fun projectionDoesNotReplaceOriginalIntensityOrResolveAnEpisode() {
        val item = episode("blue", 10).put("time_projection", JSONObject().put("intensity", 0))
        val same = journalEpisode(item, "思念")
        assertEquals("重新想起 · 尚未解决", same.label)
        assertEquals("当时强度 2 · 现在推算 0", same.value)
        assertEquals("当时强度 2", journalEpisode(item, "思念", true).value)
        assertFalse(same.value.contains("%"))
        assertEquals("强度未量化", journalEpisode(episode("rain", 10, JSONObject.NULL), "感受").value)
    }

    @Test fun onlyNormalizedDrivesUsePercentAndUnknownNeverBecomesZero() {
        assertEquals("", journalNumber(JSONObject.NULL, true))
        assertEquals("", journalNumber(Double.NaN))
        assertEquals("", journalNumber(-1))
        assertEquals("0%", journalNumber(0, true))
        assertEquals("不足 0.1%", journalNumber(.0001, true))
        assertEquals("42%", journalNumber(.42, true))
        assertEquals("2", journalNumber(2, true))
        assertEquals("3", journalNumber(3))
    }

    @Test fun strengthChangeUsesStoredBeforeAfterAndNeverInventsPriorValue() {
        val binding = JSONObject().put("sent", JSONObject().put("source", "user_message"))
        val after = JSONObject().put("value", .42).put("reason", "先休息").put("source_bindings", binding)
        val before = JSONObject().put("value", .20)
        val item = JSONObject().put("parent", "drive").put("content", JSONObject().put("before", before).put("after", after))
        assertEquals("20% → 42%", journalChange(item, "休息").value)
        assertEquals("先休息", journalReason(item))
        assertEquals(listOf("sent"), journalReferences(item))
        before.put("formed", false)
        assertEquals("记为 42%", journalChange(item, "休息").value)
    }

    @Test fun suggestionAndAdoptedSelfDescriptionRemainSeparate() {
        val proposal = JSONObject().put("record", belief("先打电话问营业时间")).put("created_at", 5).put("expected_version", 1)
        val adopted = JSONObject().put("content", belief("到桥边再决定")).put("adopted_at", 3)
        assertEquals("修改候选", journalIdentity(proposal, true)?.label)
        assertEquals("已认下", journalIdentity(adopted, false)?.label)
        assertNull(journalIdentity(proposal, false))
        assertNull(journalIdentity(adopted, true))
        adopted.getJSONObject("content").put("status", "retired")
        assertNull(journalIdentity(adopted, false))
        proposal.getJSONObject("record").put("family", "relation")
        assertNull(journalIdentity(proposal, true))
    }

    @Test fun proposalAndWithdrawalOfSameCandidateRemainTwoDatedEvents() {
        val pending = JSONObject().put("id", "same").put("record", belief("明天取伞")).put("created_at", 5)
        val proposed = JSONObject().put("id", "one").put("operation", "proposed").put("after", pending).put("at", 5)
        val withdrawn = JSONObject().put("id", "two").put("operation", "discarded").put("before", pending).put("at", 7)
        val actual = journalTimeline(listOfNotNull(journalTransition(proposed), journalTransition(withdrawn)))
        assertEquals(listOf(7L, 5L), actual.map { it.at })
        assertEquals(listOf("撤下候选", "提出候选"), actual.map { it.label })
        assertFalse(pending.has("journal_transition"))
        assertNull(journalTransition(proposed.put("operation", "superseded")))
    }

    @Test fun adoptedHistoryKeepsBeforeAndAfterAndRetirement() {
        val before = JSONObject().put("content", belief("过桥后再问"))
        val after = JSONObject().put("content", belief("过桥前问清楚")).put("version", 2)
        val history = JSONObject().put("operation", "adopted").put("before", before).put("after", after)
        val transition = requireNotNull(journalTransition(history))
        assertTrue(transition.history)
        assertTrue(transition.text.contains("过桥后再问"))
        assertTrue(transition.text.contains("过桥前问清楚"))
        after.getJSONObject("content").put("status", "retired")
        assertEquals("已停用", journalTransition(history)?.label)
    }

    @Test fun ownerAndProjectionAreRequiredAndHiddenSourceNeverFallsBackToEventById() {
        val source = episode("blue", 90)
        assertTrue(journalProjectedForRole("A", source))
        assertFalse(journalProjectedForRole("B", source))
        assertFalse(journalSourceMatches("A", "another", source))
        assertFalse(journalSourceMatches("B", "blue", source))
        source.put("private_original_omitted", true).put("visibility_notice", "隐藏")
        assertFalse(journalProjectedForRole("A", source))
        assertFalse(journalSourceMatches("A", "blue", source))
        assertEquals("受限的材料", journalSourceLabel(source))
    }

    @Test fun referencesKeepBoundMaterialsAndSingleEventsWithoutDuplicating() {
        val material = JSONObject().put("source", "retrieved_material").put("type", "memory_record")
        val bindings = JSONObject().put("m", material)
        val item = JSONObject().put("evidence", JSONArray().put("m").put(JSONObject().put("id", "event")))
            .put("content", JSONObject().put("bindings", bindings))
        assertEquals(listOf("m", "event"), journalReferences(item))
        assertEquals("当时的记忆摘录", journalSourceLabel(material))
        assertFalse(journalSourceLabel(material).contains("memory_record"))
        assertTrue(journalReferences(JSONObject()).isEmpty())
    }

    @Test fun intensityTransitionRequiresExactRecordedPredecessor() {
        val first = episode("blue", 100, 1)
        val second = episode("blue", 200, 3).put("version", 2).put("previous_version", 1)
        fun timeline(vararg source: JSONObject) =
            journalTimeline(source.map { journalEpisode(it, "思念", history = true) }).first().value
        assertEquals("强度 1 → 3", timeline(first, second))
        assertEquals("当时强度 3", timeline(second))
        assertEquals("当时强度 3", timeline(episode("red", 100, 1), second))
        assertEquals("当时强度 3", timeline(first.put("owner", "B"), second))
    }

    @Test fun modelExcerptNeedsSameOwnerPrivateWindowAndActualBody() {
        val locator = JSONObject().put("uuid", "umbrella").put("revision", 4).put("local_chat", "first")
        val source = JSONObject().put("id", "receipt").put("owner", "A").put("locator", locator)
            .put("status", "retrieved").put("text", "那天一起撑的伞")
        assertTrue(journalMaterialMatches("A", "first", "receipt", source))
        assertFalse(journalMaterialMatches("B", "first", "receipt", source))
        assertFalse(journalMaterialMatches("A", "second", "receipt", source))
        assertFalse(journalMaterialMatches("A", "first", "different", source))
        assertFalse(journalMaterialMatches("A", "first", "receipt", source.put("body_read", false)))
        source.put("body_read", true)
        locator.put("parent", "group:other")
        assertFalse(journalMaterialMatches("A", "first", "receipt", source))
    }

    @Test fun exactItemDirectoryAndAdoptionCursorUseTheirOwnShape() {
        val item = episode("blue", 8)
        assertSame(item, journalPageRows(JSONObject().put("item", item)).single())
        assertTrue(journalPageRows(JSONObject().put("item", JSONObject.NULL)).isEmpty())
        val pending = JSONObject().put("items", JSONArray().put(item)).put("next_offset", 8)
        assertSame(item, journalPageRows(pending).single())
        assertEquals(8, journalNext("inner_pending", pending, 0))
        val adopted = JSONObject().put("records", JSONArray().put(item)).put("record_count", 1)
            .put("pending_count", 12).put("next_offset", 8)
        assertSame(item, journalPageRows(adopted).single())
        assertNull(journalNext("inner", adopted, 0))
        assertEquals(8, journalNext("inner", adopted.put("record_count", 9), 0))
        assertNull(journalNext("inner", adopted, 8))
    }

    @Test fun selectedWindowMayNotChangeWhileReadingAndEmptyChatCannotOpen() {
        assertEquals("first", journalWindowForRead("first", "first"))
        assertTrue(runCatching { journalWindowForRead("first", "second") }.isFailure)
        assertTrue(runCatching { journalWindowForRead("first", null) }.isFailure)
        assertTrue(runCatching { journalWindowForRead(null, null) }.isFailure)
    }

    @Test fun windowLocalRowsAndWrappedHistoryRespectOwnerAndScope() {
        val row = JSONObject().put("owner", "A").put("local_chat", "first")
        val history = JSONObject().put("value", row)
        assertTrue(journalVisibleRow("A", "first", row))
        assertTrue(journalVisibleRow("A", "first", history))
        assertFalse(journalVisibleRow("A", "second", row))
        assertFalse(journalVisibleRow("A", "second", history))
        assertFalse(journalVisibleRow("B", "first", history))
        row.remove("local_chat")
        row.put("source_chat", "first")
        // A subject-wide adoption remains available across the owner's windows.
        assertTrue(journalVisibleRow("A", "second", row))
        assertFalse(journalVisibleRow("B", "second", row))
    }

    @Test fun enumNamesAndBooleanLiteralsCanBeExactProse() {
        for (field in listOf("kind", "description", "direction", "text", "objects", "goals", "reason",
            "meaning", "decision", "notice", "understanding", "context", "next", "account", "feeling")) {
            for (literal in listOf("now", "drop", "false", "true", "active", "user", "2.0", "  now\n")) {
                assertEquals(literal, journalField(field, literal))
            }
        }
        assertEquals("否", journalField("unresolved", false))
        assertEquals("主动放下", journalField("state", "drop"))
        assertEquals("当时", journalField("description", "当时"))
        assertEquals("准备表达", journalField("choice", "now"))
        assertEquals("now", journalField("ownership", "now"))
    }

    @Test fun datesDistinguishExperienceEntryRecallAndToolOpen() {
        val input = JSONObject().put("type", "memory_record").put("at", 21L).put("recorded_at", 23L)
            .put("memory_lane", "natural").put("locator", JSONObject().put("tool", "companion_memory"))
        assertEquals(listOf("发生" to 21L, "登记" to 23L, "回想" to 27L), journalEvidenceDates(input, true, 27L))
        assertEquals(0L, journalEvidenceDates(input, true, null).last().second)
        input.remove("recorded_at")
        assertEquals("登记" to 0L, journalEvidenceDates(input, true, null)[1])
        input.remove("memory_lane")
        input.put("_opened_by", "opened")
        assertEquals(listOf("发生" to 0L, "登记" to 0L, "查阅" to 21L, "回想" to 0L), journalEvidenceDates(input, true, null))
        input.remove("_opened_by")
        input.getJSONObject("locator").put("tool", "get_memory_by_title")
        assertEquals(listOf("发生" to 0L, "登记" to 0L, "整理更新" to 21L, "回想" to 0L), journalEvidenceDates(input, true, null))
        assertEquals(listOf("记录" to 21L), journalEvidenceDates(input, false, null))
    }

    @Test fun sourceRequiresKnownStructuredOriginAndValidShape() {
        val source = JSONObject().put("type", "memory_record")
        for (text in listOf("[周五] 先别安排", "[周五]", "{周五}", "{\"tool\":\"quoted\"}", "[]")) {
            source.put("text", text)
            assertEquals(text, journalEvidenceText(source, true))
            assertFalse(journalStructuredSource(source, text))
        }
        val edited = JSONObject().put("source", "user_edit")
        assertFalse(journalStructuredSource(edited, "[周五] 先别安排"))
        assertFalse(journalStructuredSource(edited, "{不成对"))
        assertTrue(journalStructuredSource(edited, """{"kind":"表达","family":"personality","description":"drop"}"""))
    }

    @Test fun thermometerUsesOnlyActualObservedAmounts() {
        assertNull(journalIntensity(episode("blue", 1, JSONObject.NULL)))
        assertEquals(0.0, journalIntensity(episode("blue", 1, 0)))
        assertEquals(3.25, journalIntensity(episode("blue", 1, 3.25)))
        assertEquals(.42, journalIntensity(JSONObject().put("current_value", .42)))
        assertNull(journalIntensity(JSONObject().put("current_value", -1)))
    }
}
