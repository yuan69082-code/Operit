package com.ai.assistance.operit.ui.features.toolbox.screens.filemanager

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.FindFilesResultData
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardFileSystemTools
import com.ai.assistance.operit.ui.features.toolbox.screens.filemanager.viewmodel.fileSearchTool
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FileSearchTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun caseToggleReachesTheActualFileMatcher(): Unit = runBlocking {
        val file = temp.newFile("Daisy.txt")
        val tools = StandardFileSystemTools(RuntimeEnvironment.getApplication() as Application)
        suspend fun matches(query: String, sensitive: Boolean, wildcard: Boolean): List<String> {
            val tool = fileSearchTool(temp.root.absolutePath, null, query, wildcard, sensitive)
            val result = tools.findFiles(tool)
            assertTrue(result.error, result.success)
            return (result.result as FindFilesResultData).files
        }
        assertEquals(listOf(file.absolutePath), matches("daisy", false, true))
        assertTrue(matches("daisy", true, true).isEmpty())
        assertTrue(matches("Daisy", false, false).isEmpty())
        assertEquals(listOf(file.absolutePath), matches("Daisy.txt", true, false))
    }

    @Test fun repositoryAndLinuxKeepTheChosenEnvironment() {
        for (env in listOf("linux", "repo:fixture")) {
            val request = fileSearchTool("/notes", env, "daisy", true, false)
            assertEquals("find_files", request.name)
            assertEquals(mapOf("path" to "/notes", "environment" to env, "case_insensitive" to "true",
                "pattern" to "*daisy*"), request.parameters.associate { it.name to it.value })
        }
    }
}
