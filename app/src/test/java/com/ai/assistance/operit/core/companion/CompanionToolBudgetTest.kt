package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CompanionToolBudgetTest {
    @Test fun internalStateToolPromptKeepsApiContractWithoutRepeatingTheSubjectManual() {
        val prompt = CompanionTools.prompts().single { it.name == "companion_internal_state" }
        assertTrue("Tool overview should stay concise", prompt.description.length < 300)
        assertTrue(prompt.description.contains("operit_state_report"))
        assertTrue(prompt.description.contains("get section=contract"))
        val parameters = prompt.parametersStructured.orEmpty().associateBy { it.name }
        assertTrue(parameters["definition"]?.description?.contains("time_rules") == true)
        assertTrue(parameters["definition"]?.description?.contains("not_contacted") == true)
        assertTrue(parameters["section"]?.description?.contains("inner_record_chunk") == true)
        assertTrue(parameters["evidence"]?.description?.contains("事件ID") == true)
    }

    @Test fun exhaustedWakeReturnsDenialWithoutThrowingOrIncreasingCount() {
        val budget = CompanionToolBudget()
        repeat(12) { assertTrue(budget.admit("read_file", null)) }
        repeat(50) { assertFalse(budget.admit("read_file", null)) }
        assertEquals(12, budget.used)
    }

    @Test fun exhaustedSubmissionHasADeniedReceiptAndCanReturnForClosing() {
        val budget = CompanionToolBudget()
        budget.reset(12)
        assertFalse(budget.admit("companion_life", "free_progress"))
        val result = ToolExecutionManager.wakeDenialResult("companion_life", "已达上限")
        assertEquals("已达上限", result.error)
        assertFalse(result.success)
        assertFalse(result.mayCorrectInput)
        assertEquals("denied", result.executionStatus)
        val receipt = JSONObject(result.result.toString())
        assertFalse(receipt.getBoolean("executed"))
        assertFalse(receipt.getBoolean("saved"))
        assertFalse(SubjectSubmissionRetryBudget().rejected(receipt))
        assertFalse(budget.admit("companion_life", "free_progress"))
        assertEquals(12, budget.used)
        assertEquals("", ToolExecutionManager.wakeDenialResult("read_file", "已达上限").result.toString())
    }

    @Test fun exhaustedActivityCanStillSaveActualProgressWithoutAnotherOrdinaryTool() {
        val budget = CompanionToolBudget()
        budget.reset(11)
        assertTrue(budget.admit("companion_life", "free_status"))
        val slot = "2026-12-26" to JSONObject().put("id", "A")
        fun submit(action: String, id: String, date: String = slot.first, tool: String = "companion_life"): Boolean {
            val details = JSONObject().put("date", date).put("slot_id", id).put("status", "paused").put("note", "稍后再读")
            val target = AITool(tool, listOf(ToolParameter("action", action), ToolParameter("id", id),
                ToolParameter("details", details.toString())))
            return budget.admit(tool, action, target, slot, "original")
        }
        assertTrue(submit("free_progress", "A"))
        assertTrue(submit("activity", "original"))
        assertFalse(submit("activity", "another"))
        assertFalse(submit("free_progress", "A", "2026-12-27"))
        assertFalse(submit("free_progress", "B"))
        assertFalse(budget.admit("companion_life", "free_status"))
        assertFalse(submit("free_plan", "A"))
        assertFalse(submit("free_resume", "A"))
        assertFalse(submit("activity", "original", tool = "companion_study"))
        assertFalse(budget.admit("write_file", null))
        assertEquals(12, budget.used)
    }

    @Test fun wakeCanStillArrangeOrPauseItsOwnExplorationAfterLimit() {
        val budget = CompanionToolBudget()
        repeat(12) { budget.admit("read_file", null) }
        assertTrue(budget.admit("companion_schedule", "schedule"))
        assertTrue(budget.admit("companion_schedule", "cancel"))
        assertTrue(budget.admit("companion_explore", "schedule"))
        assertTrue(budget.admit("companion_explore", "pause"))
        assertTrue(budget.admit("companion_bug", "report"))
        assertFalse(budget.admit("companion_bug", "list"))
        assertFalse(budget.admit("companion_explore", "status"))
        assertFalse(budget.admit("companion_explore", null))
        assertEquals(12, budget.used)
    }

    @Test fun nextWakeStartsWithItsOwnFullAllowance() {
        val budget = CompanionToolBudget()
        repeat(12) { budget.admit("read_file", null) }
        assertFalse(budget.admit("read_file", null))
        budget.reset()
        assertEquals(0, budget.used)
        assertTrue(budget.admit("read_file", null))
        assertEquals(1, budget.used)
    }

    @Test fun aScheduleLookupCannotBypassTheWakeLimit() {
        val budget = CompanionToolBudget(1)
        assertTrue(budget.admit("companion_schedule", "get"))
        assertFalse(budget.admit("companion_schedule", "form"))
        assertFalse(budget.admit("companion_schedule", "get"))
        assertTrue(budget.admit("companion_schedule", "set"))
        assertTrue(budget.admit("companion_schedule", "wake"))
        assertEquals(1, budget.used)
    }
}
