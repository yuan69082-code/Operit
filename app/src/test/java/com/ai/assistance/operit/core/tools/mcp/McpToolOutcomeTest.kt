package com.ai.assistance.operit.core.tools.mcp

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.ToolExecutionLimits
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.*
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class McpToolOutcomeTest {
    @get:Rule val folder = TemporaryFolder()
    private val tool = AITool("notes:append")
    private val session = mock<McpRuntimeSession>()
    private fun executor(cacheDirectory: () -> File = { folder.newFile() }): MCPToolExecutor {
        val manager = mock<MCPManager>()
        whenever(manager.getOrCreateSession("notes")).thenReturn(session)
        val context = mock<Context>()
        // A regular file cannot contain the preview directory, even when tests run as root.
        whenever(context.cacheDir).thenAnswer { cacheDirectory() }
        runBlocking {
            whenever(session.isActive()).thenReturn(true)
            whenever(session.listTools()).thenReturn(emptyList())
        }
        return MCPToolExecutor(context, manager)
    }

    @Test fun confirmedAppendSurvivesFailureToSaveTheFullPreview(): Unit = runBlocking {
        assertConfirmedPreview(executor())
    }

    @Test fun confirmedAppendKeepsItsPreviewWhenCacheAccessIsDenied(): Unit = runBlocking {
        assertConfirmedPreview(executor { throw SecurityException("synthetic cache access refusal") })
    }

    private suspend fun assertConfirmedPreview(executor: MCPToolExecutor) {
        val body = "entry saved " + "x".repeat(ToolExecutionLimits.MAX_TEXT_RESULT_LENGTH)
        val response = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", body)))
        whenever(session.callTool(eq("append"), any())).thenReturn(McpRuntimeCallResult(true, response))
        val result = executor.invoke(tool)
        assertTrue(result.success)
        assertTrue(result.result.toString().startsWith("entry saved"))
        assertFalse(result.result.toString().contains("Full MCP result saved to file"))
        verify(session, times(1)).callTool(eq("append"), any())
    }

    @Test fun distinguishALostReplyAToolReportedErrorAndAPredispatchRejection() = runBlocking {
        val executor = executor()
        whenever(session.callTool(eq("append"), any()))
            .thenAnswer { throw IOException("closed while waiting for reply") }
            .thenReturn(McpRuntimeCallResult(false, null, "timeout after append", toolReportedError = true))
            .thenReturn(McpRuntimeCallResult(false, null, "Client not initialized"))
            .thenAnswer { throw McpToolNotDispatchedException("Remote MCP plugin notes is not connected") }
        val lost = executor.invoke(tool)
        assertFalse(lost.success)
        assertEquals("unknown", lost.executionStatus)
        assertTrue(lost.error.orEmpty().contains("closed while waiting for reply"))
        val reported = executor.invoke(tool)
        assertFalse(reported.success)
        assertEquals("unknown", reported.executionStatus)
        assertEquals("timeout after append", reported.error)
        assertTrue(reported.result.toString().contains("核对目标记录"))
        val rejected = executor.invoke(tool)
        assertFalse(rejected.success)
        assertEquals("Client not initialized", rejected.error)
        assertNull(rejected.executionStatus)
        val disconnected = executor.invoke(tool)
        assertFalse(disconnected.success)
        assertNull(disconnected.executionStatus)
        assertEquals("Remote MCP plugin notes is not connected", disconnected.error)
    }

    @Test fun cancelledToolIsNotConvertedToABusinessFailure(): Unit = runBlocking {
        val executor = executor()
        whenever(session.callTool(eq("append"), any())).thenAnswer { throw CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) { executor.invoke(tool) }
        verify(session, times(1)).callTool(eq("append"), any())
    }

    @Test fun declaredTypesAndNestedJsonReachTheToolIntact(): Unit = runBlocking {
        val executor = executor()
        val schema = """{"type":"object","properties":{"id":{"type":"string"},"literal":{"type":["null","string"]},"items":{"type":"array"},"meta":{"type":"object"},"count":{"type":"integer"},"scale":{"type":"number"},"flag":{"anyOf":[{"type":"boolean"},{"type":"null"}]}}}"""
        whenever(session.listTools()).thenReturn(listOf(McpRuntimeTool("append", "", schema)))
        whenever(session.callTool(eq("append"), any())).thenReturn(McpRuntimeCallResult(true, JSONObject()))
        val args = mapOf("id" to "0007", "literal" to "false", "items" to """["03",null,"true"]""",
            "meta" to """{"selector":"[1]","unset":null}""", "count" to "4294967296", "scale" to "1e3", "flag" to "null")
        assertTrue(executor.invoke(AITool(tool.name, args.map { ToolParameter(it.key, it.value) })).success)
        val sent = argumentCaptor<Map<String, Any?>>()
        verify(session).callTool(eq("append"), sent.capture())
        assertEquals(mapOf("id" to "0007", "literal" to "false", "items" to listOf("03", null, "true"),
            "meta" to mapOf("selector" to "[1]", "unset" to null), "count" to 4294967296L, "scale" to 1000.0, "flag" to null), sent.firstValue)
    }

    @Test fun invalidBooleanAndCancelledDiscoveryDoNotDispatch(): Unit = runBlocking {
        val executor = executor()
        val schema = """{"type":"object","properties":{"flag":{"type":"boolean"}}}"""
        whenever(session.listTools()).thenReturn(listOf(McpRuntimeTool("append", "", schema)))
            .thenAnswer { throw CancellationException("cancelled during discovery") }
        val rejected = executor.invoke(AITool(tool.name, listOf(ToolParameter("flag", "perhaps"))))
        assertFalse(rejected.success)
        assertTrue(rejected.mayCorrectInput)
        assertTrue(rejected.error.orEmpty().contains("flag"))
        assertThrows(CancellationException::class.java) { executor.invoke(tool) }
        verify(session, never()).callTool(any(), any())
    }
}
