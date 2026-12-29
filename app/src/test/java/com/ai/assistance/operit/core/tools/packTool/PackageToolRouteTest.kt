package com.ai.assistance.operit.core.tools.packTool

import com.ai.assistance.operit.core.tools.LocalizedText
import com.ai.assistance.operit.core.tools.PackageTool
import com.ai.assistance.operit.core.tools.PackageToolExecutor
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolPackage
import com.ai.assistance.operit.core.tools.javascript.JsToolManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.*

class PackageToolRouteTest {
    private val description = LocalizedText.of("fixture")
    private val scripts = mock<JsToolManager>()
    private val executor = PackageToolExecutor(ToolPackage("notes", description, listOf(
        PackageTool("archive_read", description, emptyList(), "archive script"),
        PackageTool("read", description, emptyList(), "current script")
    )), mock(), scripts)

    @Test fun streamingUsesTheSameExactRegistrationAsDirectCalls(): Unit = runBlocking {
        whenever(scripts.executeScript(any<String>(), any<AITool>())).thenAnswer { call ->
            flowOf(ToolResult(call.getArgument<AITool>(1).name, true, StringResultData(call.getArgument(0))))
        }
        for ((name, script) in listOf("read" to "current script", "archive_read" to "archive script")) {
            val tool = AITool("notes:$name")
            assertTrue(executor.validateParameters(tool).valid)
            assertEquals(script, executor.invoke(tool).result.toString())
            assertEquals(script, executor.invokeAndStream(tool).single().result.toString())
        }
    }

    @Test fun mismatchedOrMissingNamesNeverExecuteAPackageScript(): Unit = runBlocking {
        for (name in listOf("other:read", "read", "notes:ead", "notes:missing")) {
            val tool = AITool(name)
            assertFalse(executor.validateParameters(tool).valid)
            val direct = executor.invoke(tool)
            val streamed = executor.invokeAndStream(tool).single()
            assertFalse(streamed.success)
            assertEquals(direct.error, streamed.error)
        }
        verifyNoInteractions(scripts)
    }
}
