package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CompanionActionContractTest {
    @Test fun resumingAnActivityDistinguishesLookupsFromWrites() {
        assertTrue(SubjectActions.isReadOnly("companion_todo","thoughts"))
        assertFalse(SubjectActions.isReadOnly("companion_todo","thought"))
        assertTrue(SubjectActions.isReadOnly("companion_study","activity"))
        assertFalse(SubjectActions.isReadOnly("companion_life","activity"))
        assertTrue(SubjectActions.isReadOnly("companion_internal_state","form"))
        assertFalse(SubjectActions.isReadOnly("companion_internal_state","budget"))
        for (action in listOf("help","get","list","attachment"))
            assertTrue(action,SubjectActions.isReadOnly(SurpriseTool.NAME, action))
        for (action in listOf("create","edit","send","open","contribute","milestone","cancel"))
            assertFalse(action,SubjectActions.isReadOnly(SurpriseTool.NAME, action))
    }

    @Test fun reviewCannotUseAFormOrLookupToClaimSavedChanges() {
        val row = JSONObject("""{"id":"slot","status":"planned","activity":"review","targets":["diary"]}""")
        val plan = JSONObject().put("version",1).put("items",JSONArray().put(row))
        val result = JSONObject("""{"target":"diary","reviewed":"日记","organization":"changed","reason":"分类","action_ids":["op"],"refinement":"none"}""")
        val progress = JSONObject("""{"expected_version":1,"slot_id":"slot","status":"completed","note":"整理"}""")
            .put("review_results",JSONArray().put(result))
        fun receipt(action: String) = JSONObject("""{"status":"completed","receipt":{"success":true}}""")
            .put("request",JSONObject().put("tool","companion_diary").put("parameters",
                JSONArray().put(JSONObject().put("name","action").put("value",action))))
        for (action in listOf("form","get","list")) {
            assertThrows(IllegalArgumentException::class.java) {
                PrivateTimePolicy.progress(JSONObject(plan.toString()),progress) { receipt(action) }
            }
        }
        // A successful save also needs a real target and a link to this slot.
        assertThrows(IllegalArgumentException::class.java) { PrivateTimePolicy.progress(plan,progress) { receipt("save") } }
        val activity = JSONObject("""{"id":"a","owner":"r","source_chat":"c","parent":"private"}""")
        val part = JSONObject("""{"parent":"a","owner":"r","source_chat":"c","activity_id":"a","kind":"operation",
            "content":{"status":"completed","action_id":"op"}}""")
        val proof = ReviewEvidence("r", { kind, id -> when (kind to id) {
            "activity" to "a" -> activity
            "activity_part" to "a:tool:op:completed" -> part
            else -> null
        } }, { _, _ -> null })
        val save = receipt("save").put("owner","r").put("parent","private").put("source_chat","c")
            .put("id","op").put("at",10).put("finished_at",12)
        save.getJSONObject("request").getJSONArray("parameters").put(JSONObject().put("name","date").put("value","2026-12-27"))
        save.getJSONObject("receipt").put("text", """{"id":"d","owner":"r","edited_by":"r","date":"2026-12-27","version":1,"updated":11}""")
        row.put("activity_ids",JSONArray().put("a"))
        PrivateTimePolicy.progress(plan,progress,proof) { save }
        assertEquals("completed",row.getString("status"))
    }

    @Test fun editingAnEpisodeDoesNotRequestClearingExistingAssociations() {
        val existing = SubjectSubmissionForms.episodeTemplate("one", 2)
        assertEquals(2,existing.getInt("expected_version"))
        assertFalse(existing.has("objects"))
        assertFalse(existing.has("goals"))
        assertTrue(SubjectSubmissionForms.episodeTemplate("two",0).has("goals"))
    }

    @Test fun preDispatchValidationIsCorrectableButAnUnknownWriteIsNot() {
        val issue = assertThrows(InternalStateReportIssue::class.java) {
            SubjectLife.acknowledgementIds(JSONObject().put("ids", JSONArray()))
        }
        val rejected = SubjectActions.registrationRejection("companion_life", issue)
        assertTrue(rejected.mayCorrectInput)
        assertTrue(rejected.error.orEmpty().contains("details.ids"))
        val failed = SubjectActions.registrationRejection("companion_life", IllegalStateException("storage"))
        assertFalse(failed.mayCorrectInput)
        assertEquals("denied", failed.executionStatus)
    }

    @Test fun mirroredSleepNeverIssuesASecondWakeDecision() {
        val remote = JSONObject().put("replica_only", true)
        assertFalse(SubjectLife.ownsRest(null, null) { false })
        assertTrue(SubjectLife.ownsRest(null, null) { true })
        assertTrue(SubjectLife.ownsRest(JSONObject(), null) { false })
        assertFalse(SubjectLife.ownsRest(remote, null) { true })
        assertFalse(SubjectLife.ownsRest(null, remote) { false })
    }
}
