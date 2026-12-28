package com.ai.assistance.operit.ui.features.chat.webview.workspace

import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceEditorFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = WorkspaceFileLocation("/same.txt", "repo:A")
    private val b = WorkspaceFileLocation("/same.txt", "repo:B")
    private fun directory(env: String?) = File(temp.root, when (env) {
        "repo:A" -> "a"
        "repo:B" -> "b"
        else -> "android"
    }).apply { mkdirs() }
    private fun disk(location: WorkspaceFileLocation) = File(directory(location.environment), location.path.removePrefix("/"))
    private val calls = mutableListOf<AITool>()

    // These synthetically mapped providers implement the backend's create_only contract with CREATE_NEW.
    private fun dispatch(tool: AITool, deny: Boolean = false): ToolResult {
        calls += tool
        val args = tool.parameters.associate { it.name to it.value }
        val file = disk(WorkspaceFileLocation(args.getValue("path"), args["environment"]))
        if (deny) return ToolResult(tool.name, false, StringResultData(""), "permission denied")
        return try {
            val content = when (tool.name) {
                "read_file_full" -> { assertEquals("true", args["text_only"]); file.readText() }
                "write_file" -> {
                    val bytes = args.getValue("content").toByteArray()
                    if (args["create_only"] == "true") Files.write(file.toPath(), bytes, StandardOpenOption.CREATE_NEW)
                    else file.writeBytes(bytes)
                    ""
                }
                else -> error(tool.name)
            }
            ToolResult(tool.name, true, StringResultData(content))
        } catch (_: FileAlreadyExistsException) {
            ToolResult(tool.name, false, StringResultData(""), "already exists")
        }
    }

    private fun read(ref: WorkspaceFileLocation): OpenFileInfo {
        val result = dispatch(ref.readText())
        return OpenFileInfo(ref.path, result.result.toString(), 0, environment = ref.environment)
    }

    @Test fun twoProvidersWithSamePathSaveOnlyTheFileThatWasOpened() {
        disk(a).writeText("KEEP-0123456789")
        disk(b).writeText("B-source")
        var tabs = WorkspaceEditorTabs().open(read(a)).open(read(b)).edit(b, "B-source-EDIT")
        assertEquals(2, tabs.files.size)
        assertEquals(setOf(b), tabs.dirty)
        val snapshot = tabs.files[tabs.active]
        val receipt = dispatch(snapshot.writeEditedText())
        tabs = tabs.afterSave(snapshot, receipt, close = true)
        assertEquals(listOf(a), tabs.files.map { it.location })
        assertTrue(tabs.dirty.isEmpty())
        assertEquals("KEEP-0123456789", disk(a).readText())
        assertEquals("B-source-EDIT", disk(b).readText())
        assertNotEquals(a.cacheId(), b.cacheId())
        assertEquals(listOf("repo:A", "repo:B", "repo:B"), calls.map { it.parameters.last().value })
    }

    @Test fun rejectedWriteKeepsTabAndDraftForBothSaveButtons() {
        disk(b).writeText("original")
        val tabs = WorkspaceEditorTabs().open(read(b)).edit(b, "only in editor")
        val snapshot = tabs.files.single()
        val failure = dispatch(snapshot.writeEditedText(), deny = true)
        for (close in listOf(false,true)) {
            assertSame(tabs, tabs.afterSave(snapshot, failure, close))
            assertEquals("only in editor", tabs.files.single().content)
            assertEquals(setOf(b), tabs.dirty)
        }
        assertEquals("original", disk(b).readText())
    }

    @Test fun lateReceiptCannotCloseNewerOrReopenedDraftEvenWithSameContent() {
        disk(b).writeText("initial")
        val first = WorkspaceEditorTabs().open(read(b)).edit(b, "submitted")
        val snapshot = first.files.single()
        val receipt = dispatch(snapshot.writeEditedText())
        val editedBack = first.edit(b, "newer").edit(b, "submitted")
        val reopened = first.close(b).open(read(b)).edit(b, "changed").edit(b, "submitted")
        for (current in listOf(editedBack, reopened)) {
            assertSame(current, current.afterSave(snapshot, receipt, close = true))
            assertEquals(setOf(b), current.dirty)
        }
    }

    @Test fun savingWithoutClosingLeavesBothTabsAndOnlyClearsSavedDraft() {
        disk(a).writeText("A")
        disk(b).writeText("B")
        val tabs = WorkspaceEditorTabs().open(read(a)).open(read(b)).edit(a, "A2").edit(b, "B2")
        val snapshot = tabs.files.first()
        val updated = tabs.afterSave(snapshot, dispatch(snapshot.writeEditedText()), close = false)
        assertEquals(setOf(b), updated.dirty)
        assertEquals(listOf(a,b), updated.files.map { it.location })
        assertEquals(b, updated.files[updated.active].location)
    }

    @Test fun createOnlyPreservesExistingFileWhileExplicitEmptySaveStillWorks() {
        disk(a).writeText("KEEP-0123456789")
        assertFalse(dispatch(a.createFile()).success)
        assertEquals(15L, disk(a).length())
        assertTrue(dispatch(b.createFile()).success)
        assertEquals(0L, disk(b).length())
        assertFalse(dispatch(b.createFile()).success)
        assertTrue(dispatch(read(a).copy(content = "").writeEditedText()).success)
        assertEquals(0L, disk(a).length())
        assertFalse(calls.last().parameters.any { it.name == "create_only" })
    }

    @Test fun defaultAndroidAndExplicitAndroidAddressTheSameTabAndPreserveWireEnvironment() {
        val file = OpenFileInfo("/a", "text", 0)
        val explicit = file.copy(environment = "android")
        val tabs = WorkspaceEditorTabs().open(file).open(explicit)
        assertEquals(1, tabs.files.size)
        assertEquals(file.location, explicit.location)
        assertFalse(file.writeEditedText().parameters.any { it.name == "environment" })
        assertEquals("android", explicit.writeEditedText().parameters.single { it.name == "environment" }.value)
    }

    @Test fun sameLinuxPathOnDifferentSessionsKeepsDistinctDraftsAndRoutes() {
        val first = OpenFileInfo("/same.txt", "A", 0, environment = "linux", linuxSource = "SSH 1")
        val second = first.copy(content = "B", linuxSource = "SSH 2")
        val tabs = WorkspaceEditorTabs().open(first).open(second).edit(first.location, "A-draft")
        assertEquals(listOf("A-draft", "B"), tabs.files.map { it.content })
        assertEquals(setOf(first.location), tabs.dirty)
        assertNotEquals(first.location.cacheId(), second.location.cacheId())
        for (request in listOf(first.location.readText(), first.location.tool("read_file_binary"),
            first.location.createFile(), tabs.files.first().writeEditedText())) {
            assertEquals("SSH 1", request.parameters.single { it.name == ToolInputs.WORKSPACE_LINUX_SOURCE }.value)
        }
        assertFalse(a.readText().parameters.any { it.name == ToolInputs.WORKSPACE_LINUX_SOURCE })
    }

    @Test fun reboundBookmarkWithSameNameCannotReplaceAnOpenDraftOrItsSaveTarget() {
        val old = OpenFileInfo("/same.txt", "B", 0, environment = "repo:B", safSource = "original")
        val replacement = old.copy(content = "D", safSource = "replacement")
        val tabs = WorkspaceEditorTabs().open(old).edit(old.location, "B draft").open(replacement)
        val draft = tabs.files.first()
        assertEquals(listOf("B draft", "D"), tabs.files.map { it.content })
        assertEquals(setOf(old.location), tabs.dirty)
        assertNotEquals(draft.location.cacheId(), replacement.location.cacheId())
        for (request in listOf(draft.location.readText(), draft.location.tool("read_file_binary"), draft.writeEditedText())) {
            assertEquals("original", request.parameters.single { it.name == ToolInputs.WORKSPACE_SAF_SOURCE }.value)
        }
        val rejected = ToolResult("write_file", false, StringResultData(""), "changed")
        assertSame(tabs, tabs.afterSave(draft, rejected, true))
    }
}
