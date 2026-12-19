package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OriginBudgetTest {
    @Test fun aSingleWakingReceiptSurvivesBothDrawsWithoutExtendingOtherTurns() {
        val row = material("wake").put("waking_recall", true)
            .put("cross_night", JSONObject().put("kind", "dream_process").put("id", "prior").put("version", 8))
        val payload = JSONObject().put("inner_structure", JSONObject()).put("category_events", JSONObject())
            .put("unions", JSONObject()).put("retrieved_materials", JSONArray().put(row))
            .put("fixed", "景".repeat(850))
        val original = "灯".repeat(8)
        row.put("text", original).put("recall_mode", "fragment")
        val small = SubjectMaterialBudget.select(payload, 2048, singleWakeId = "wake")
        assertEquals(2048, small.getJSONObject("material_budget").getInt("limit_tokens"))
        assertEquals(1, small.getJSONArray("retrieved_materials").length())
        val complete = JSONArray().put(JSONObject().put("actor", "environment").put("text", "雪".repeat(66)))
            .put(JSONObject().put("actor", "subject").put("text", "风".repeat(60))).toString()
        assertTrue(SubjectMaterialBudget.estimate(complete) <= 300)
        row.put("text", complete).put("recall_mode", "full")
        for (id in listOf(null, "unrelated")) {
            val denied = SubjectMaterialBudget.select(payload, 2048, singleWakeId = id)
            assertEquals(0, denied.getJSONArray("retrieved_materials").length())
            assertEquals(2048, denied.getJSONObject("material_budget").getInt("limit_tokens"))
        }
        val delivered = SubjectMaterialBudget.select(payload, 2048, singleWakeId = "wake")
        assertEquals(1, delivered.getJSONArray("retrieved_materials").length())
        assertEquals(complete, delivered.getJSONArray("retrieved_materials").getJSONObject(0).getString("text"))
        val limit = delivered.getJSONObject("material_budget").getInt("limit_tokens")
        assertTrue(limit <= SubjectMaterialBudget.MAX_TOKENS)
        assertTrue(SubjectMaterialBudget.estimate(delivered.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= limit)
        row.put("text", "景".repeat(20000))
        val tooLarge = SubjectMaterialBudget.select(payload, 2048, singleWakeId = "wake")
        assertEquals(0, tooLarge.getJSONArray("retrieved_materials").length())
        assertEquals(2048, tooLarge.getJSONObject("material_budget").getInt("limit_tokens"))
        row.put("text", complete).remove("waking_recall")
        val regular = SubjectMaterialBudget.select(payload, 2048, singleWakeId = "wake")
        assertEquals(0, regular.getJSONArray("retrieved_materials").length())
        assertEquals(2048, regular.getJSONObject("material_budget").getInt("limit_tokens"))
    }

    private fun material(id: String, role: String = "a", version: Int = 3, kind: String = "dream_process") =
        JSONObject().put("id", id).put("owner", role).put("type", "dream_not_reality")
            .put("status", "retrieved").put("text", "我在雨夜走过那条红色的长廊")
            .put("locator", JSONObject().put("id", "old").put("kind", kind).put("version", version))

    @Test fun sharedSpellingIsNotACommonSource() {
        val rows = listOf(material("a"), material("b", "other"), material("v", version = 2),
            material("meaning", kind = "dream_understanding").put("type", "subject_dream_understanding"))
        assertTrue(MaterialEvidence.duplicateOf(rows).isEmpty())
    }

    @Test fun onlyOneCopyAcrossInputsButDifferentInterpretationStays() {
        val source = JSONObject().put("inner_structure", JSONObject()).put("category_events", JSONObject())
            .put("unions", JSONObject()).put("retrieved_materials", JSONArray().put(material("a")))
            .put("host_materials", JSONArray().put(material("b")).put(material("c", kind = "dream_understanding")
                .put("type", "subject_dream_understanding").put("text", "我怀念的是告别前的那顿饭")))
        val sourceText = source.toString()
        val trace = JSONArray()
        val sent = SubjectMaterialBudget.select(source, 2048, trace)
        val rows = listOf("retrieved_materials", "host_materials").flatMap { field ->
            val array = sent.getJSONArray(field)
            (0 until array.length()).map { array.getJSONObject(it) }
        }
        assertEquals(1, rows.count { it.getString("type") == "dream_not_reality" })
        assertEquals(1, rows.count { it.getString("type") == "subject_dream_understanding" })
        assertEquals(sourceText, source.toString())
        assertTrue(SubjectMaterialBudget.estimate(sent.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 2048)
    }

    @Test fun anOversizedDuplicateCannotCrowdOutAShortExcerpt() {
        val short = material("short")
        val long = material("long").put("text", "额外的内容".repeat(4000) + short.getString("text"))
        val source = JSONObject().put("inner_structure", JSONObject()).put("category_events", JSONObject())
            .put("unions", JSONObject()).put("retrieved_materials", JSONArray().put(long).put(short))
        val selection = SubjectMaterialBudget.select(source, 2048).getJSONArray("retrieved_materials")
        assertEquals(1, selection.length())
        assertEquals("short", selection.getJSONObject(0).getString("id"))
    }
}
