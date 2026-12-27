package com.ai.assistance.operit.ui.features.toolbox.screens.tooltester

import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ToolTesterWorkspaceTest {
    @get:Rule val temp = TemporaryFolder()

    private fun tool(name: String, vararg parameters: Pair<String, String>) =
        AITool(name, parameters.map { ToolParameter(it.first, it.second) })

    private fun write(path: File, value: String) = tool("write_file", "path" to path.path, "content" to value)
    private fun cleanup(path: File) = tool("delete_file", "path" to path.path, "recursive" to "false")
    private val calls = mutableListOf<AITool>()
    private var beforeDelete: (() -> Unit)? = null

    // Quarantine each synthetic file selected for cleanup. No actual delete or network tool runs.
    private fun execute(tool: AITool): ToolResult {
        calls += tool
        val params = tool.parameters.associate { it.name to it.value }
        val ok = when (tool.name) {
            "make_directory" -> File(params.getValue("path")).mkdirs()
            "write_file" -> {
                val file = File(params.getValue("path"))
                file.parentFile.mkdirs()
                file.writeText(params.getValue("content"))
                true
            }
            "zip_files" -> { File(params.getValue("destination")).writeText("synthetic archive"); true }
            "unzip_files" -> {
                val extracted = File(params.getValue("destination"), "files/test_file.txt")
                extracted.parentFile.mkdirs()
                extracted.writeText("fixture")
                true
            }
            "delete_file" -> {
                assertEquals("false", params.getValue("recursive"))
                val file = File(params.getValue("path"))
                beforeDelete?.invoke()
                beforeDelete = null
                if (file.isDirectory && file.listFiles()!!.isNotEmpty()) false
                else file.renameTo(File(temp.root, "receipt-${calls.size}"))
            }
            else -> error("Unexpected test invocation: ${tool.name}")
        }
        return ToolResult(tool.name, ok, StringResultData(""), if (ok) null else "directory is not empty")
    }

    @Test fun newRunKeepsExistingPublicFilesAndAnotherRunsFiles() {
        val old = File(temp.newFolder("public"), "test_file.txt").apply { writeText("old user fixture") }
        val cache = temp.newFolder("cache")
        val first = ToolTestWorkspace(cache)
        val second = ToolTestWorkspace(cache)
        assertNotEquals(first.directory, second.directory)
        assertFalse(first.directory.exists())
        val firstFile = File(first.directory, "files/test_file.txt")
        val secondFile = File(second.directory, "files/test_file.txt")
        assertTrue(first.execute(write(firstFile, "one"), ::execute).success)
        assertTrue(second.execute(write(secondFile, "two"), ::execute).success)
        assertTrue(first.execute(cleanup(first.directory), ::execute).success)
        assertTrue(first.finished)
        assertFalse(first.directory.exists())
        assertEquals("old user fixture", old.readText())
        assertEquals("two", secondFile.readText())
        assertTrue(calls.filter { it.name == "delete_file" }.all { request ->
            File(request.parameters.first { it.name == "path" }.value).toPath().startsWith(first.directory.toPath())
        })
    }

    @Test fun unclaimedCleanupAndExistingRunNameAreNeverAdopted() {
        val run = ToolTestWorkspace(temp.root)
        assertTrue(runCatching { run.execute(cleanup(run.directory), ::execute) }.isFailure)
        assertFalse(run.directory.exists())
        assertTrue(run.directory.mkdir())
        val keep = File(run.directory, "test_file.txt").apply { writeText("untouched") }
        assertTrue(runCatching { run.execute(write(keep, "replace"), ::execute) }.isFailure)
        assertTrue(runCatching { run.execute(cleanup(run.directory), ::execute) }.isFailure)
        assertEquals("untouched", keep.readText())
        assertTrue(calls.isEmpty())
    }

    @Test fun unexpectedFileBlocksOverwriteAndCleanup() {
        val run = ToolTestWorkspace(temp.root)
        val data = File(run.directory, "files/test_file.txt")
        run.execute(write(data, "first"), ::execute)
        val foreign = File(data.parentFile, "personal-note.txt").apply { writeText("keep") }
        val count = calls.size
        assertTrue(runCatching { run.execute(write(data, "second"), ::execute) }.isFailure)
        assertTrue(runCatching { run.execute(cleanup(run.directory), ::execute) }.isFailure)
        assertEquals(count, calls.size)
        assertEquals("first", data.readText())
        assertEquals("keep", foreign.readText())
    }

    @Test fun replacedOwnedFileAndOutsideTargetsArePreserved() {
        val run = ToolTestWorkspace(temp.root)
        val outside = temp.newFile("old.txt").apply { writeText("outside") }
        val own = File(run.directory, "files/test_file.txt")
        run.execute(write(own, "owned"), ::execute)
        Files.move(own.toPath(), File(temp.root, "original").toPath())
        own.writeText("foreign replacement")
        val count = calls.size
        assertTrue(runCatching { run.execute(cleanup(run.directory), ::execute) }.isFailure)
        assertTrue(runCatching { run.execute(write(outside, "overwrite"), ::execute) }.isFailure)
        assertTrue(runCatching { run.execute(cleanup(temp.root), ::execute) }.isFailure)
        val leakedUpload = tool("multipart_request", "files" to """[{"file_path":"${outside.path}"}]""")
        assertTrue(runCatching { run.execute(leakedUpload, ::execute) }.isFailure)
        assertEquals(count, calls.size)
        assertEquals("outside", outside.readText())
        assertEquals("foreign replacement", own.readText())
    }

    @Test fun failedWriteDoesNotAuthorizeRemovalOfDiscoveredOutput() {
        val run = ToolTestWorkspace(temp.root)
        val partial = File(run.directory, "files/test_file.txt")
        val failed = run.execute(write(partial, "not committed")) { request ->
            partial.parentFile.mkdirs()
            partial.writeText("uncertain result")
            ToolResult(request.name, false, StringResultData(""), "partial write")
        }
        assertFalse(failed.success)
        assertTrue(runCatching { run.execute(cleanup(run.directory), ::execute) }.isFailure)
        assertEquals("uncertain result", partial.readText())
        assertTrue(calls.isEmpty())
    }

    @Test fun lateForeignChildSurvivesMidCleanup() {
        val run = ToolTestWorkspace(temp.root)
        val own = File(run.directory, "files/test_file.txt")
        run.execute(write(own, "owned"), ::execute)
        val late = File(own.parentFile, "late.txt")
        beforeDelete = { late.writeText("keep") }
        val result = run.execute(cleanup(run.directory), ::execute)
        assertFalse(result.success)
        assertFalse(run.finished)
        assertEquals("keep", late.readText())
        assertTrue(calls.filter { it.name == "delete_file" }.none { request -> request.parameters.any { it.value == late.path } })
    }

    @Test fun archiveAndExtractedOutputsCanBeCleanedWithoutDeletingAnUnrelatedDirectory() {
        val run = ToolTestWorkspace(temp.root)
        val inputs = File(run.directory, "files")
        val zip = File(run.directory, "test.zip")
        val dest = File(run.directory, "unzipped")
        run.execute(tool("make_directory", "path" to inputs.path), ::execute)
        run.execute(write(File(inputs, "test_file.txt"), "fixture"), ::execute)
        run.execute(tool("zip_files", "source" to inputs.path, "destination" to zip.path), ::execute)
        run.execute(tool("unzip_files", "source" to zip.path, "destination" to dest.path), ::execute)
        assertEquals("fixture", File(dest, "files/test_file.txt").readText())
        assertTrue(run.execute(cleanup(run.directory), ::execute).success)
        assertTrue(run.finished)
        assertTrue(runCatching { run.execute(cleanup(run.directory), ::execute) }.isFailure)
        assertTrue(runCatching { run.execute(write(zip, "stale"), ::execute) }.isFailure)
        assertFalse(run.directory.exists())
    }
}
