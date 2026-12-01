package com.ai.assistance.operit.core.companion

import android.app.Application
import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ParameterValueType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SubjectMaterialBudgetTest {
    @Test fun sourceDuplicatesAreRemovedOnlyWhenTheReplacementIsActuallySelected() {
        fun raw() = JSONObject().put("id", "raw").put("type", "saved_chat_excerpt").put("text", "四点绕路买了肠粉加鸡蛋")
            .put("evidence_keys", JSONArray().put("chat:one:100"))
        fun memory(prefix: String) = JSONObject().put("id", "memory").put("type", "memory_record")
            .put("text", prefix + "四点绕路买了肠粉加鸡蛋").put("evidence_keys", JSONArray().put("chat:one:100"))
        val source = payload().put("retrieved_materials", JSONArray().put(raw()).put(memory("当时原话：")))
        val trace = JSONArray()
        val result = SubjectMaterialBudget.select(source, 2048, trace)
        assertEquals(1, result.getJSONArray("retrieved_materials").length())
        assertTrue(trace.toString().contains("duplicate_of:memory"))
        val oversized = payload().put("retrieved_materials", JSONArray().put(raw()).put(memory("超长背景".repeat(5000))))
        val smallTrace = JSONArray()
        val small = SubjectMaterialBudget.select(oversized, 2048, smallTrace)
        assertEquals("raw", small.getJSONArray("retrieved_materials").getJSONObject(0).getString("id"))
        assertTrue(smallTrace.toString().contains("material_budget"))
        assertFalse(small.toString().contains("duplicate_of")) // diagnostics never occupy model input
        assertEquals(result.toString(), SubjectMaterialBudget.select(source, 2048).toString()) // available again next turn
    }

    @Test fun anInterpretationAndARealEventAreNotMergedEvenWithIdenticalWords() {
        val rows = listOf("saved_chat_excerpt", "subject_experience").map { type -> JSONObject()
            .put("id", type).put("type", type).put("text", "我希望参与讨论这件事情")
            .put("evidence_keys", JSONArray().put("chat:one:100")) }
        assertTrue(MaterialEvidence.duplicateOf(rows).isEmpty())
    }
    @Test fun standingNotesAndOldRecallShareOneBudgetAndDoNotDuplicate() {
        val source = payload().put("_concern_config", JSONObject().put("old", 1).put("mode", "rotation"))
        repeat(4) { index -> source.getJSONArray("retrieved_materials").put(JSONObject()
            .put("id", "note-$index").put("type", "subject_direction").put("selection_reason", "STANDING_CONCERN")
            .put("text", "当前简况$index，不含完整历史")) }
        repeat(30) { index -> source.getJSONArray("retrieved_materials").put(JSONObject()
            .put("id", "old-$index").put("type", "subject_experience").put("text", "以前形成的认识$index")) }
        val seen = mutableSetOf<String>()
        repeat(6) { cursor ->
            val selected = SubjectMaterialBudget.select(JSONObject(source.toString()).put("material_selection_cursor", cursor))
            assertFalse(selected.has("_concern_config"))
            assertTrue(SubjectMaterialBudget.estimate(selected.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 2048)
            val rows = selected.getJSONArray("retrieved_materials")
            val ids = (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }
            assertEquals(ids.size, ids.distinct().size)
            repeat(4) { assertTrue(ids.contains("note-$it")) }
            val old = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.optBoolean("old_recall") }
            assertEquals(1, old.size)
            seen += old.single().getString("id")
        }
        assertTrue(seen.size > 1)
        assertFalse(source.toString().contains("old_recall"))
    }

    @Test fun enormousRequestedSlotsDoNotAllocateUnboundedOldRecallOrEvictRest() {
        val source = payload().put("_concern_config", JSONObject().put("old", Int.MAX_VALUE).put("mode", "random"))
        source.getJSONArray("retrieved_materials").put(JSONObject().put("id", "rest")
            .put("type", "subject_rest").put("control_state", true).put("text", "当前休息状态"))
        repeat(50) { index -> source.getJSONArray("retrieved_materials").put(JSONObject().put("id", "past-$index")
            .put("type", "subject_experience").put("text", "原始理解".repeat(100))) }
        val result = SubjectMaterialBudget.select(source)
        assertEquals("rest", result.getJSONArray("retrieved_materials").getJSONObject(0).getString("id"))
        assertTrue(SubjectMaterialBudget.estimate(result.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 2048)
        assertTrue(result.getJSONObject("material_budget").getJSONObject("omitted_counts").getInt("retrieved_materials") > 0)
    }

    private fun payload() = JSONObject().put("inner_structure", JSONObject()
        .put("identity", JSONArray()).put("selected", JSONArray()).put("pending", JSONArray())
        .put("catalogue", JSONArray()).put("pending_ids", JSONArray()))
        .put("category_events", JSONObject().put("episodes", JSONArray()).put("focus", JSONArray()))
        .put("unions", JSONObject().put("items", JSONArray()))
        .put("retrieved_materials", JSONArray()).put("host_materials", JSONArray())
        .put("states", JSONArray()).put("important_changes", JSONArray()).put("experiences", JSONArray())
        .put("thoughts", JSONArray()).put("candidates", JSONArray()).put("state_catalog", JSONArray())

    @Test fun completeObjectsCompeteUnderOneBudgetWithoutMutatingSource() {
        val source = payload()
        for (i in 0..20) {
            source.getJSONObject("inner_structure").getJSONArray("selected")
                .put(JSONObject().put("id", "inner$i").put("text", "长期偏好".repeat(40)))
            source.getJSONObject("unions").getJSONArray("items")
                .put(JSONObject().put("id", "union$i").put("meaning", "多种理解".repeat(40)))
            source.getJSONArray("retrieved_materials").put(JSONObject().put("id", "memory$i").put("text", "原有材料".repeat(40)))
        }
        val original = source.toString()
        val small = SubjectMaterialBudget.select(source)
        val large = SubjectMaterialBudget.select(source, 16384)
        assertTrue(SubjectMaterialBudget.estimate(small.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 2048)
        assertTrue(SubjectMaterialBudget.estimate(large.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 16384)
        assertEquals(original, source.toString())
        assertTrue(small.getJSONObject("material_budget").getJSONObject("omitted_counts").getInt("unions.items") > 0)
        val selected = small.getJSONObject("inner_structure").getJSONArray("selected")
        for (i in 0 until selected.length()) assertEquals("长期偏好".repeat(40), selected.getJSONObject(i).getString("text"))
        assertFalse(small.getJSONObject("material_budget").getBoolean("exact"))
    }

    @Test fun oversizeIdentityIsExplicitlyOmittedAndNeverReplacedOrTruncated() {
        val source = payload()
        source.getJSONObject("inner_structure").getJSONArray("identity").put(
            JSONObject().put("id", "self").put("description", "持续身份".repeat(3000)))
        val selected = SubjectMaterialBudget.select(source)
        assertEquals(1, selected.getJSONObject("material_budget").getJSONObject("omitted_counts").getInt("inner_structure.identity"))
        assertEquals(0, selected.getJSONObject("inner_structure").getJSONArray("identity").length())
        assertEquals(1, source.getJSONObject("inner_structure").getJSONArray("identity").length())
    }
    @Test fun currentRestControlSurvivesCrowdedHistoryInsideTheSameBudget() {
        val source = payload()
        repeat(40) {
            source.getJSONArray("retrieved_materials").put(JSONObject().put("id", "old-$it").put("text", "旧材料".repeat(200)))
            source.getJSONObject("inner_structure").getJSONArray("catalogue").put(JSONObject().put("id", "catalog-$it"))
        }
        val rest = JSONObject().put("storage_kind", "rest").put("id", "current").put("owner", "one")
            .put("version", 10).put("at", 100).put("content", JSONObject().put("state", "resting")
                .put("mode", "sleep").put("until", 200).put("meaning", "原始理由".repeat(10_000))
                .put("source_bindings", JSONObject().put("old", "历史来源".repeat(10_000))))
        source.getJSONArray("retrieved_materials").put(SubjectRestDreams.restControl(rest))
        val selected = SubjectMaterialBudget.select(source)
        val rows = selected.getJSONArray("retrieved_materials")
        assertTrue((0 until rows.length()).any { rows.getJSONObject(it).optString("id") == "material:rest:current:10" })
        assertTrue(SubjectMaterialBudget.estimate(selected.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 2048)
        assertFalse(selected.toString().contains("历史来源"))
        assertEquals(40_000, rest.getJSONObject("content").getString("meaning").length)
    }

    @Test fun currentFoundationValuesRemainReachableWithoutDisplacingWholeDomains() {
        val source = payload().put("foundation", JSONObject().put("drive_values", JSONArray((0..6).map {
            JSONObject().put("id", "drive-$it").put("value", 0.2).put("version", 1)
        })).put("available", JSONArray()).put("legacy_pending", JSONArray()))
        source.getJSONObject("inner_structure").getJSONArray("selected")
            .put(JSONObject().put("id", "actual-preference").put("text", "喜欢直说，特殊场合会温和表达"))
        repeat(100) { source.getJSONArray("state_catalog").put(JSONObject().put("description", "旧类别的完整说明".repeat(50))) }
        val original = source.toString()
        for (cursor in 0..6) {
            val selected = SubjectMaterialBudget.select(JSONObject(original).put("material_selection_cursor", cursor))
            val values = selected.getJSONObject("foundation").getJSONArray("drive_values")
            val ids = (0 until values.length()).map { values.getJSONObject(it).getString("id") }
            assertTrue(ids.contains("drive-$cursor"))
            assertEquals(ids.size, ids.distinct().size)
            assertTrue(selected.getJSONObject("inner_structure").getJSONArray("selected").length() > 0)
            assertTrue(SubjectMaterialBudget.estimate(selected.toString()) + SubjectMaterialBudget.ENVELOPE_RESERVE <= 2048)
        }
        assertEquals(original, source.toString())
    }

    @Test fun estimatorDistinguishesScriptsAndDoesNotCallLengthTokens() {
        assertTrue(SubjectMaterialBudget.estimate("中文".repeat(100)) > SubjectMaterialBudget.estimate("ab".repeat(100)))
        assertTrue(SubjectMaterialBudget.estimate("🙂".repeat(100)) > 100)
        try { SubjectMaterialBudget.select(payload(), 16385); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun fullWindowCountsInputOnceAndIncludesEnabledOutputReserve() {
        val p = ModelParameter("max", "output", "max_tokens", defaultValue = 500, currentValue = 500,
            isEnabled = true, valueType = ParameterValueType.INT)
        val result = SubjectRequestWindow.check(1800, listOf(p), 2048)
        assertEquals(2300L, result.totalEstimate)
        assertTrue(result.exceeds)
        assertNull(SubjectRequestWindow.check(1800, listOf(p.copy(isEnabled = false)), 2048).outputReserve)
    }

    @Test fun nativeReadProofRejectsForeignTruncatedAndUntrustedResults() {
        val f = InternalStateFrame("f", "role", "chat", 0, 10, setOf("input"), emptyMap(), 1)
        val json = JSONObject().put("item", JSONObject().put("id", "x").put("version", 2)).toString()
        val native = com.ai.assistance.operit.core.tools.InternalStateReadResultData(json, "role", "chat", "inner", true)
        fun members(data: com.ai.assistance.operit.core.tools.ToolResultData, delivered: String = json): Map<String, Int> {
            val original = CurrentRequestContext.stage(listOf(PromptTurn(PromptTurnKind.USER, "取回")),
                RuntimeContextSections(internalStateFrame = f)) + PromptTurn(PromptTurnKind.TOOL_RESULT, delivered, "companion_internal_state")
            return requireNotNull(CurrentRequestContext.internalStateFrame(SubjectToolMaterials.attach(original, 20,
                listOf(com.ai.assistance.operit.data.model.ToolResult("companion_internal_state", true, data))))).interactionMembers
        }
        assertEquals(mapOf("inner:x" to 2), members(native))
        assertTrue(members(native.copy(owner = "other")).isEmpty())
        assertTrue(members(native.copy(chatId = "other-window")).isEmpty())
        assertTrue(members(native.copy(privateContext = false)).isEmpty())
        assertTrue(members(native, json.take(10)).isEmpty())
        assertTrue(members(com.ai.assistance.operit.core.tools.StringResultData(json)).isEmpty())
    }

    @Test fun actualToolContinuationBindsResultOnceAndKeepsFailureText() {
        val f = InternalStateFrame("f", "role", "chat", 0, 10, setOf("input"), emptyMap(), 1)
        val original = CurrentRequestContext.stage(listOf(PromptTurn(PromptTurnKind.USER, "查资料")),
            RuntimeContextSections(internalStateFrame = f)) +
            PromptTurn(PromptTurnKind.TOOL_RESULT, "query_memory failed: offline", toolName = "query_memory")
        val bound = SubjectToolMaterials.attach(original, 20)
        val updated = requireNotNull(CurrentRequestContext.internalStateFrame(bound))
        assertEquals(1, updated.materialSources.size)
        val source = JSONObject(updated.materialSources.values.single())
        assertEquals("query_memory failed: offline", source.getString("text"))
        assertEquals("tool_result", source.getString("type"))
        assertEquals(bound, SubjectToolMaterials.attach(bound, 21))
        assertEquals(1, bound.count { it.content.contains("query_memory failed: offline") })
        assertTrue(updated.eventIds == f.eventIds) // Not a new real-world episode.
        val second = SubjectToolMaterials.attach(bound +
            PromptTurn(PromptTurnKind.TOOL_RESULT, "query_memory failed: offline", toolName = "query_memory"), 22)
        assertEquals(2, requireNotNull(CurrentRequestContext.internalStateFrame(second)).materialSources.size)
        assertEquals(second, SubjectToolMaterials.attach(second, 23))
    }
}
