package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic report failures; corrections must not rewrite valid meaning or bypass provenance. */
class StateReportRepairTest {
    private val frame = InternalStateFrame("state-frame:current", "owner", "chat", 0, 1,
        setOf("input:current"), emptyMap(), 1)
    private fun report() = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray())
    private fun output(patch: JSONObject) = "<operit_state_report>$patch</operit_state_report>"
    private fun issue(rule: String, path: String) = InternalStateReportIssue("schema", path, rule)

    @Test fun readUnionVersionIsAvailableToTheSameFrameWithoutNewAdoptionRights() {
        val body=JSONObject().put("item",JSONObject().put("id","u").put("version",7)).toString()
        val receipt=com.ai.assistance.operit.data.model.ToolResult(toolName="companion_internal_state",success=true,
            result=com.ai.assistance.operit.core.tools.InternalStateReadResultData(body,frame.roleId,frame.chatId,"union",true))
        val turns=com.ai.assistance.operit.core.chat.CurrentRequestContext.bindInternalStateFrame(com.ai.assistance.operit.core.chat.CurrentRequestContext.stage(listOf(
            com.ai.assistance.operit.core.chat.hooks.PromptTurn(com.ai.assistance.operit.core.chat.hooks.PromptTurnKind.TOOL_RESULT,body,"companion_internal_state")),com.ai.assistance.operit.core.chat.RuntimeContextSections()),frame)
        val next=requireNotNull(com.ai.assistance.operit.core.chat.CurrentRequestContext.internalStateFrame(SubjectToolMaterials.attach(turns,2,listOf(receipt))))
        assertEquals(7,next.interactionMembers["union:u"])
        assertEquals(frame.id,next.id); assertEquals(frame.eventSequence,next.eventSequence)
        assertEquals(frame.innerPending,next.innerPending)
    }

    @Test fun submissionRetriesOnlyStopForExplicitNonRecoverableFailures() {
        val budget=SubjectSubmissionRetryBudget()
        val a=JSONObject().put("retry_key","operation-a")
        val b=JSONObject().put("retry_key","operation-b")
        assertFalse(budget.rejected(a)); assertFalse(budget.rejected(b))
        repeat(20) { assertFalse(budget.rejected(a)) }
        assertFalse(budget.rejected(b))
        assertTrue(SubjectSubmissionRetryBudget().rejected(JSONObject().put("stop_repair",true)))
    }

    @Test fun repairLookupCannotExecuteActionsOrSmuggleAnExtraResponse() {
        assertEquals("source",StateReportRepairReader.lookup("<operit_state_lookup>{\"section\":\"source\",\"id\":\"input:current\",\"offset\":0}</operit_state_lookup>")!!.getString("section"))
        assertEquals("contract",StateReportRepairReader.lookup("<think>private</think><operit_state_lookup>{\"section\":\"contract\"}</operit_state_lookup>")!!.getString("section"))
        assertNull(StateReportRepairReader.lookup(output(report())))
        assertThrows(IllegalArgumentException::class.java) { StateReportRepairReader.lookup("<operit_state_lookup>{\"section\":\"save\"}</operit_state_lookup>") }
        assertThrows(IllegalArgumentException::class.java) { StateReportRepairReader.lookup("<operit_state_lookup>{\"section\":\"source\"}</operit_state_lookup>execute") }
    }
    @Test fun truncatedPrivateDraftRemainsAvailableWithoutLeakingIntoPublicText() {
        val stream=InternalStateReportStream()
        assertEquals("hello",stream.appendDeferringFailure("hello<operit_state_report>{\"frame_id\":\"state-frame:current\",\"updates\":["))
        assertThrows(InternalStateReportStream.ProtocolException::class.java) { stream.finish() }
        assertTrue(stream.rejectedDraft().contains("state-frame:current"))
        assertNull(stream.report)
    }
    @Test fun repairLookupsNeedRealEventIdsAndIgnoreOnlyProtocolMetadata() {
        val meta = com.ai.assistance.operit.util.ChatMarkupRegex.openAiResponsesOutputItemMetaTag("e30=")
        val raw = meta + """<operit_state_lookup>{"section":"source","id":"input:current"}</operit_state_lookup>"""
        val text = com.ai.assistance.operit.util.ChatMarkupRegex.structuredReply(raw)
        assertEquals("input:current", requireNotNull(StateReportRepairReader.lookup(text)).getString("id"))
        val missing = assertThrows(InternalStateReportIssue::class.java) {
            StateReportRepairReader.lookup("""<operit_state_lookup>{"section":"source"}</operit_state_lookup>""")
        }
        assertEquals("QUERY_ID_REQUIRED", missing.rule)
        assertTrue(missing.hint.contains("id"))
    }

    @Test fun missingJudgmentOrVersionOnlyAllowsOneField() {
        for ((field, key, value) in listOf(Triple("episodes", "attention", "aside"), Triple("life", "expected_version", 0))) {
            val row = JSONObject().put("id", "original").put("evidence", JSONArray().put("input:current"))
            val draft = report().put(field, JSONArray().put(row))
            val error = issue(if (key == "attention") "EXPECTED_STRING" else "VERSION_NUMBER", "$field[0].$key")
            val plan = requireNotNull(StateReportRepair.plan(error, draft, frame))
            val patch = JSONObject().put(key, value)
            val result = plan.apply(draft, output(patch)).getJSONArray(field).getJSONObject(0)
            assertEquals(value, result.get(key))
            assertEquals("input:current", result.getJSONArray("evidence").getString(0))
            assertFalse(row.has(key))
            assertThrows(IllegalArgumentException::class.java) { plan.apply(draft, output(patch.put("id", "replacement"))) }
            assertNull(StateReportRepair.plan(issue("VERSION_CHANGED", "$field[0].expected_version"), draft, frame))
        }
    }

    @Test fun missingEvidenceRequiresAnActualDeliveredReferenceOrStops() {
        val row = JSONObject().put("id", "event").put("evidence", JSONArray())
        val draft = report().put("episodes", JSONArray().put(row))
        val plan = requireNotNull(StateReportRepair.plan(issue("EVIDENCE_REQUIRED", "episodes[0].evidence"), draft, frame))
        assertThrows(StateReportRepair.NoMatchingSource::class.java) { plan.apply(draft, output(JSONObject())) }
        assertThrows(IllegalArgumentException::class.java) { plan.apply(draft, output(JSONObject().put("source_ref", "guess"))) }
        val fixed = plan.apply(draft, output(JSONObject().put("source_ref", "input:current")))
        assertEquals("input:current", fixed.getJSONArray("episodes").getJSONObject(0).getJSONArray("evidence").getString(0))
        assertEquals(0, row.getJSONArray("evidence").length())
    }

    @Test fun frameCorrectionRequiresHostValueAndPreservesAllOtherFields() {
        for (wrong in listOf("", "1796440889028", "prediction-ticket")) {
            val original = report().put("frame_id", wrong)
                .put("decisions", JSONArray().put(JSONObject().put("id", "decision").put("meaning", "unchanged")))
            val before = original.toString()
            val repair = requireNotNull(StateReportRepair.plan(issue(if (wrong.isBlank()) "REQUIRED_STRING" else "FRAME", "frame_id"), original, frame))
            assertThrows(IllegalArgumentException::class.java) {
                repair.apply(original, output(JSONObject().put("frame_id", "state-frame:someone-else")))
            }
            assertThrows(IllegalArgumentException::class.java) {
                repair.apply(original, output(JSONObject().put("frame_id", frame.id).put("decisions", JSONArray())))
            }
            val corrected = repair.apply(original, output(JSONObject().put("frame_id", frame.id)))
            assertEquals(frame.id, corrected.getString("frame_id"))
            assertEquals(original.getJSONArray("decisions").toString(), corrected.getJSONArray("decisions").toString())
            assertEquals(before, original.toString())
        }
        assertNull(StateReportRepair.plan(issue("FRAME", "frame"), report(), frame))
        assertNull(StateReportRepair.plan(issue("FRAME", "frame"), report().put("frame_id", "wrong")))
    }

    @Test fun knownMisplacedDreamPlanGetsPreciseDiagnosticAndLosslessMove() {
        val rest = JSONObject().put("expected_version", 3).put("state", "resting").put("mode", "sleep")
            .put("meaning", "original meaning").put("evidence", JSONArray().put("input:current"))
        val dream = JSONObject().put("steps", 3).put("theme_mode", "random")
        val original = report().put("rest", rest).put("dream_plan", dream)
        val before = original.toString()
        val failure = assertThrows(InternalStateReportIssue::class.java) { InternalStateReportDiagnostics.validate(original) }
        assertEquals("dream_plan", failure.path)
        val repair = requireNotNull(StateReportRepair.plan(failure, original, frame))
        val expected = JSONObject(rest.toString()).put("dream_plan", dream)
        val corrected = repair.apply(original, output(JSONObject().put("rest", expected)))
        assertFalse(corrected.has("dream_plan"))
        assertEquals(InnerStructure.hash(expected), InnerStructure.hash(corrected.getJSONObject("rest")))
        assertEquals(before, original.toString())
        assertThrows(IllegalArgumentException::class.java) {
            repair.apply(original, output(JSONObject().put("rest", JSONObject(expected.toString()).put("meaning", "changed"))))
        }
        original.getJSONObject("rest").put("dream_plan", JSONObject().put("steps", 1))
        assertNull(StateReportRepair.plan(failure, original, frame))
    }

    @Test fun unknownRootFieldIsNotExposedOrAutomaticallyDropped() {
        val original = report().put("private-user-text", "private")
        val failure = assertThrows(InternalStateReportIssue::class.java) { InternalStateReportDiagnostics.validate(original) }
        assertEquals("$", failure.path)
        assertFalse(failure.message.orEmpty().contains("private"))
        assertNull(StateReportRepair.plan(failure, original, frame))
    }

    @Test fun versionCorrectionCannotRewriteDecisionMeaningOrEvidence() {
        val decision = JSONObject().put("id", "decision").put("meaning", "keep this choice")
            .put("status", "chosen").put("evidence", JSONArray().put("input:current"))
        val original = report().put("decisions", JSONArray().put(decision))
        val repair = requireNotNull(StateReportRepair.plan(issue("VERSION_NUMBER", "decisions[0].expected_version"), original, frame))
        val correctedDecision = JSONObject(decision.toString()).put("expected_version", 0)
        val corrected = repair.apply(original, output(JSONObject().put("decisions", JSONArray().put(correctedDecision))))
        InternalStateReportDiagnostics.validate(corrected)
        assertEquals(0, corrected.getJSONArray("decisions").getJSONObject(0).getInt("expected_version"))
        assertThrows(IllegalArgumentException::class.java) {
            repair.apply(original, output(JSONObject().put("decisions", JSONArray()
                .put(JSONObject(correctedDecision.toString()).put("evidence", JSONArray().put("made-up-source"))))))
        }
        assertFalse(decision.has("expected_version"))
    }

    @Test fun overlongNewIdCanBeCorrectedWithoutChangingAnExistingRecordOrReference() {
        for (field in listOf("episodes", "decisions")) {
            val longId = "x".repeat(69)
            val row = JSONObject().put("id", longId).put("expected_version", 0)
                .put("evidence", JSONArray().put("input:current"))
            if (field == "episodes") row.put("op", "appraise")
            val original = report().put(field, JSONArray().put(row))
            val error = issue("TEXT_LENGTH", "$field[0].id")
            val repair = requireNotNull(StateReportRepair.plan(error, original, frame))
            val corrected = repair.apply(original, output(JSONObject().put("id", "short")))
            val expected = JSONObject(original.toString())
            expected.getJSONArray(field).getJSONObject(0).put("id", "short")
            assertEquals(InnerStructure.hash(expected), InnerStructure.hash(corrected))
            assertEquals(longId, row.getString("id"))
            assertThrows(IllegalArgumentException::class.java) {
                repair.apply(original, output(JSONObject().put("id", "short").put("evidence", JSONArray())))
            }
            row.put("expected_version", 1)
            assertNull(StateReportRepair.plan(error, original, frame))
            row.put("expected_version", 0)
            original.put("unions", JSONArray().put(JSONObject().put("member", longId)))
            assertNull(StateReportRepair.plan(error, original, frame))
        }
    }

    @Test fun sourceAndStaleVersionFailuresAreNeverGuessedAway() {
        val original = report().put("action_feedback", JSONArray()).put("decisions", JSONArray())
        assertNull(StateReportRepair.plan(issue("SOURCE_NOT_DELIVERED", "action_feedback[0].evidence[1]"), original, frame))
        assertNull(StateReportRepair.plan(issue("VERSION_CHANGED", "decisions[0].expected_version"), original, frame))
    }

    @Test fun sourceCorrectionChangesOnlyOneReferenceAndRequiresDeliveredId() {
        val materialId = "material:action:real:3"
        val source = JSONObject().put("id", materialId).put("type", "actual_operation")
            .put("text", "actual result").put("locator", JSONObject().put("action_id", "real"))
        val bound = frame.copy(materialSources = mapOf(materialId to source.toString()))
        val feedback = JSONObject().put("id", "feedback").put("expected_version", 0).put("action_id", "real")
            .put("result_source", materialId).put("meaning", "original interpretation")
            .put("evidence", JSONArray().put("input:current").put("material:action:spliced:3"))
        val original = report().put("action_feedback", JSONArray().put(feedback))
        val before = original.toString()
        val failure = issue("SOURCE_NOT_DELIVERED", "action_feedback[0].evidence[1]")
        val repair = requireNotNull(StateReportRepair.plan(failure, original, bound))
        assertThrows(IllegalArgumentException::class.java) {
            repair.apply(original, output(JSONObject().put("source_ref", "material:action:unread:3")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            repair.apply(original, output(JSONObject().put("source_ref", materialId).put("meaning", "rewritten")))
        }
        val corrected = repair.apply(original, output(JSONObject().put("source_ref", materialId)))
        val expected = JSONObject(before)
        expected.getJSONArray("action_feedback").getJSONObject(0).getJSONArray("evidence").put(1, materialId)
        assertEquals(InnerStructure.hash(expected), InnerStructure.hash(corrected))
        assertEquals(before, original.toString())
    }
}
