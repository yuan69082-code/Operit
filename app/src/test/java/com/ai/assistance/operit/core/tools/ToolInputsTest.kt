package com.ai.assistance.operit.core.tools

import com.ai.assistance.operit.api.chat.enhance.ConversationMarkupManager
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolInvocation
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.model.ToolValidationResult
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ToolInputsTest {
    @Test fun conflictingPayloadsAreRejectedBeforeDispatchAndOneEmptyPayloadRemainsValid() = runBlocking {
        var invoked = 0
        val executor = object : ToolExecutor {
            override fun invoke(tool: AITool): ToolResult {
                invoked++
                return ToolResult(tool.name, true, StringResultData("ok"))
            }
        }
        for ((name, key) in listOf("write_file" to "content", "write_file_binary" to "base64Content",
            "create_file" to "new", "apply_file" to "new")) {
            val one = ToolParameter(key, "")
            val conflict = AITool(name, listOf(one, ToolParameter(key, "WFla")))
            val before = invoked
            val refused = ToolExecutionManager.executeToolSafely(ToolInvocation(conflict, "", 0..0), executor).single()
            assertTrue(refused.mayCorrectInput)
            assertTrue(refused.error.orEmpty().contains(key))
            assertEquals(before, invoked)
            assertNull(ToolInputs.rejection(AITool(name, listOf(one)), executor))
        }
        val repeated = List(2) { ToolParameter("content", "line") }
        assertNull(ToolInputs.rejection(AITool("package:append", repeated), executor))
    }

    @Test fun emptyCopyEndpointsInheritTheSharedEnvironment() {
        fun route(vararg fields: Pair<String, String>) = ToolInputs.copyEnvironments(
            AITool("copy_file", fields.map { ToolParameter(it.first, it.second) })
        )
        for (empty in listOf("", " ", "\t")) {
            assertEquals("linux" to "linux", route("environment" to "linux", "dest_environment" to empty))
            assertEquals("linux" to "linux", route("environment" to "linux", "source_environment" to empty))
            assertEquals("repo:A" to "repo:A", route("environment" to "repo:A", "dest_environment" to empty))
        }
        assertEquals("android" to "android", route())
        assertEquals("linux" to "android", route("environment" to "linux", "dest_environment" to "android"))
        assertEquals("repo:A" to "android", route("environment" to "repo:A", "source" to "content://a/document/1",
            "destination" to "/sdcard/new.txt"))
    }

    @Test fun onlyDeclaredReadFiltersCanBeOmitted() {
        val read = AITool("group_chat", listOf(ToolParameter("action", "events"),
            ToolParameter("status", "  "), ToolParameter("from", "0"),
            ToolParameter("__operit_package_chat_id", "")))
        assertEquals(listOf("action", "from", "__operit_package_chat_id"),
            ToolInputs.normalize(read).parameters.map { it.name })
        for (tool in listOf(
            read.copy(name = "package:events"),
            AITool("group_chat", listOf(ToolParameter("action", "events"), ToolParameter("status", "null"))),
            AITool("group_chat", listOf(ToolParameter("action", "save_memory"), ToolParameter("chat_id", ""))),
            AITool("write_file", listOf(ToolParameter("content", "")))
        )) assertSame(tool, ToolInputs.normalize(tool))
    }

    @Test fun rejectionIsDecidedBeforeInvocationAndNeverInferredFromText() = runBlocking {
        val executor = object : ToolExecutor {
            override fun validateParameters(tool: AITool) = ToolValidationResult(false, "bad input")
            override fun invoke(tool: AITool): ToolResult = error("must not perform the operation")
        }
        val result = ToolExecutionManager.executeToolSafely(
            ToolInvocation(AITool("package:test"), "", 0..0), executor
        ).single()
        fun tagged(r: ToolResult) = ConversationMarkupManager.formatToolResultForMessage(r).contains("【本轮可纠正】")
        assertTrue(result.mayCorrectInput)
        assertTrue(tagged(result.copy(executionStatus = "failed")))
        assertFalse(tagged(result.copy(correctableInput = false)))
        val saved = result.copy(success = true, error = null, correctableInput = false)
        val combined = ToolExecutionManager.aggregateToolResults("package:test", flowOf(saved, result))
        assertEquals("partial", combined.executionStatus)
        assertFalse(tagged(combined))
        for (status in listOf("unknown", "partial", "cancelled", "denied", "completed")) {
            assertFalse(tagged(result.copy(executionStatus = status)))
        }
    }
}
