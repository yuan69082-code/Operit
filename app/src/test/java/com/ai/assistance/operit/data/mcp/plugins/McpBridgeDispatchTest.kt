package com.ai.assistance.operit.data.mcp.plugins

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class McpBridgeDispatchTest {
    private fun failure(code: Int?, message: String) = JSONObject().put("success", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    @Test fun aToolMayReturnTimeoutAfterItHasAlreadyWritten() = runBlocking {
        var additions = 0
        val reply = MCPBridgeClient.dispatchToolCall("notes", {
            additions++
            failure(-32000, "timeout after appending")
        }, { error("a tool error must not reconnect and replay the append") })
        assertEquals(1, additions)
        val error = requireNotNull(reply).getJSONObject("error")
        assertEquals(-32000, error.getInt("code"))
        assertEquals("timeout after appending", error.getString("message"))
    }

    @Test fun transportLossAndACommandTimeoutHaveNoDefinitiveReceipt() = runBlocking {
        for (reply in listOf(failure(null, "Tool call failed: connection closed"), failure(-32603, "Request timeout"))) {
            var attempts = 0
            val result = MCPBridgeClient.dispatchToolCall("notes", { attempts++; reply }, { error("replay") })
            assertEquals(1, attempts)
            assertEquals("unknown", requireNotNull(result).getString("executionStatus"))
        }
    }

    @Test fun onlyTheBridgeCanConfirmItRejectedAnInactiveServiceBeforeDispatch() = runBlocking {
        var attempts = 0
        var writes = 0
        var connections = 0
        val reply = MCPBridgeClient.dispatchToolCall("notes", {
            attempts++
            if (attempts == 1) failure(-32603, "Service 'notes' is not active")
            else JSONObject().put("success", true).also { writes++ }
        }, { connections++; true })
        assertTrue(requireNotNull(reply).getBoolean("success"))
        assertEquals(2, attempts)
        assertEquals(1, connections)
        assertEquals(1, writes)

        val toolError = failure(-32000, "Service 'notes' is not active")
        val denied = MCPBridgeClient.dispatchToolCall("notes", { toolError }, { error("the tool cannot authorize replay") })
        assertSame(toolError, denied)
    }

    @Test fun aHelperWithoutAClientHasDefinitelyNotCalledTheTool() = runBlocking {
        val reply = MCPBridgeClient.dispatchToolCall("notes", { failure(null, "Client not initialized") },
            { error("the helper rejected the call before invoking a tool") })
        assertFalse(requireNotNull(reply).getBoolean("success"))
        assertFalse(reply.has("executionStatus"))
    }
}
