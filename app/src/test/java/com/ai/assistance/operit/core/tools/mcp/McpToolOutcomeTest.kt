package com.ai.assistance.operit.core.tools.mcp

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.ToolExecutionLimits
import com.ai.assistance.operit.data.model.AITool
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
}
