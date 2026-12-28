package com.ai.assistance.operit.core.tools.defaultTool.debugger

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.core.tools.defaultTool.standard.LinuxFileSystemTools
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DebuggerEnvironmentRoutingTest {
    private fun tool(name: String, vararg fields: Pair<String, String>) =
        AITool(name, fields.map { ToolParameter(it.first, it.second) })

    @Test fun mixedCaseLinuxNeverReachesAndroidPathHandling() = runBlocking {
        val calls = mutableListOf<String>()
        // The real terminal manager starts a session. Observe the selected backend without starting one.
        val linux = Mockito.mock(LinuxFileSystemTools::class.java) { call ->
            when (call.method.name) {
                "writeFile", "deleteFile" -> {
                    val request = call.arguments.first() as AITool
                    calls.add(request.name)
                    ToolResult(request.name, true, StringResultData("linux"))
                }
                else -> Mockito.RETURNS_DEFAULTS.answer(call)
            }
        }
        val context = RuntimeEnvironment.getApplication() as Application
        val debugger = Mockito.mock(DebuggerFileSystemTools::class.java, Mockito.withSettings().useConstructor(context)
            .defaultAnswer { call ->
                if (call.method.name == "getLinuxTools") linux else call.callRealMethod()
            })
        // '~' is legal only on Linux. A regression must fail validation before reaching a device shell.
        for (name in listOf("linux", "Linux", "LINUX", " Linux ")) {
            val path = "path" to "~/same.txt"
            val env = "environment" to name
            assertTrue(debugger.writeFile(tool("write_file", env, path, "content" to "xyz")).success)
            assertTrue(debugger.deleteFile(tool("delete_file", env, path)).success)
        }
        assertEquals(List(4) { listOf("write_file", "delete_file") }.flatten(), calls)
        val typo = debugger.writeFile(tool("write_file", "environment" to "linuz", "path" to "~/same.txt", "content" to "xyz"))
        assertTrue(typo.mayCorrectInput)
        assertTrue(typo.error.orEmpty().contains("environment"))
        assertEquals(8, calls.size)
    }

    @Test fun onlyAbsentOrBlankDefaultsToAndroidAndBookmarkNamesKeepCase() {
        fun env(vararg values: String) = ToolInputs.fileEnvironment(
            AITool("write_file", values.map { ToolParameter("environment", it) })
        )
        assertEquals("android", env())
        for (v in listOf("", " ", "\t", " Android ")) assertEquals("android", env(v))
        assertEquals("repo:Book A", env(" REPO:Book A "))
        assertNull(env("repo"))
        assertNull(env("repo:"))
        assertNull(env("linuz"))
        assertNull(env("", "linux"))
        assertNull(ToolInputs.fileEnvironment(tool("unzip_files", "environment" to "repo:A"), allowRepository = false))
        assertEquals("repo", ToolInputs.fileEnvironment(tool("read_file",
            "environment" to "repo", "path" to "content://cloud/document/12")))
    }

    @Test fun mixedCopyStillResolvesEachEndpointIndependently() {
        val uri = "content://cloud/document/12"
        val local = "/sdcard/copy.txt"
        for (env in listOf("repo", "repo:Book A")) {
            for (blank in listOf("", " ", "\t")) {
                for ((src, dst) in listOf(uri to local, local to uri)) {
                    val expected = if (src == uri) env to "android" else "android" to env
                    assertEquals(expected, ToolInputs.copyEnvironments(tool("copy_file", "source" to src,
                        "destination" to dst, "environment" to env, "dest_environment" to blank)))
                }
            }
        }
        assertEquals("linux" to "android", ToolInputs.copyEnvironments(tool("copy_file",
            "environment" to " Linux ", "source_environment" to " ", "dest_environment" to "ANDROID")))
    }
}
