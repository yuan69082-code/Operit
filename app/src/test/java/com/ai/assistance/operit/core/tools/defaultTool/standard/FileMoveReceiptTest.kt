package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FileMoveReceiptTest {
    @get:Rule val temp = TemporaryFolder()
    private fun move(source: File, destination: File) = runBlocking {
        StandardFileSystemTools(RuntimeEnvironment.getApplication()).moveFile(AITool("move_file",
            listOf(ToolParameter("source", source.path), ToolParameter("destination", destination.path))))
    }

    private fun copy(source: File, destination: File) = runBlocking {
        StandardFileSystemTools(RuntimeEnvironment.getApplication()).copyFile(AITool("copy_file",
            listOf(ToolParameter("source", source.path), ToolParameter("destination", destination.path))))
    }

    @Test fun copyingTheSameFileOrAnotherLinkLeavesItsBytesUntouched() {
        val source = temp.newFile("note").also { it.writeText("keep this text") }
        val hardLink = Files.createLink(temp.root.resolve("also-note").toPath(), source.toPath()).toFile()
        for (destination in listOf(source, hardLink)) {
            val result = copy(source, destination)
            assertEquals("keep this text", source.readText())
            assertTrue(result.success)
            val receipt = JSONObject(result.result.toJson())
            assertEquals(source.path, receipt.getString("path"))
            assertEquals(destination.path, receipt.getString("destination"))
            assertFalse(receipt.getBoolean("changed"))
        }
    }

    @Test fun mergeMovesTheLinkAndNeverDeletesTheOutsideTree() {
        val outside = temp.newFolder("unrelated")
        val only = outside.resolve("only").also { it.writeText("original") }
        val source = temp.newFolder("draft")
        val target = temp.newFolder("published")
        target.resolve("existing").writeText("keep")
        val link = Files.createSymbolicLink(source.resolve("alias").toPath(), outside.toPath())
        val moved = target.resolve("alias").toPath()
        try {
            val result = move(source, target)
            assertTrue("the linked folder is outside the move", only.isFile)
            assertEquals("original", only.readText())
            assertTrue(result.success)
            assertFalse(source.exists())
            assertEquals(outside.toPath(), Files.readSymbolicLink(moved))
            assertEquals("keep", target.resolve("existing").readText())
        } finally {
            Files.deleteIfExists(link)
            if (Files.isSymbolicLink(moved)) Files.delete(moved)
        }
    }

    @Test fun movingOntoAHardLinkAndCopyingAnAlreadyLinkedTreeAreNoOps() {
        val source = temp.newFolder("source")
        val target = temp.newFolder("target")
        val note = source.resolve("original").also { it.writeText("one") }
        val other = Files.createLink(target.resolve("original").toPath(), note.toPath()).toFile()
        for (result in listOf(move(note, other), copy(source, target))) {
            assertTrue(result.success)
            assertFalse(JSONObject(result.result.toJson()).getBoolean("changed"))
        }
        assertEquals("one", note.readText())
        assertEquals("one", other.readText())
    }

    @Test fun completedTransfersNameTheActualDestination() {
        val original = temp.newFile("original").also { it.writeText("source") }
        val saved = temp.root.resolve("copy")
        val renamed = temp.root.resolve("renamed")
        for ((result, dest) in listOf(copy(original, saved) to saved, move(original, renamed) to renamed)) {
            assertTrue(result.success)
            assertEquals("source", dest.readText())
            val data = JSONObject(result.result.toJson())
            assertEquals(dest.path, data.getString("destination"))
            assertTrue(data.getBoolean("changed"))
        }
    }

    @Test fun mergingCrossLinkedNamesDoesNotOverwriteAnotherOriginal() {
        val source = temp.newFolder("draft")
        val target = temp.newFolder("published")
        val first = source.resolve("one").also { it.writeText("one") }
        val second = source.resolve("two").also { it.writeText("two") }
        Files.createLink(target.resolve("one").toPath(), second.toPath())
        Files.createLink(target.resolve("two").toPath(), first.toPath())
        assertTrue(move(source, target).success)
        assertFalse(source.exists())
        assertEquals("one", target.resolve("one").readText())
        assertEquals("two", target.resolve("two").readText())
        assertEquals(setOf("one", "two"), target.list()!!.toSet())
    }

    @Test fun mergeMoveKeepsHardLinkedDestinationFileWhenRemovingSource() {
        val source = temp.newFolder("draft")
        val destination = temp.newFolder("published")
        val note = source.resolve("note").also { it.writeText("the full draft") }
        Files.createLink(destination.resolve("note").toPath(), note.toPath())
        source.resolve("appendix").writeText("new chapter")
        assertTrue(move(source, destination).success)
        assertFalse(source.exists())
        assertEquals("the full draft", destination.resolve("note").readText())
        assertEquals("new chapter", destination.resolve("appendix").readText())
    }

    @Test fun directoryCannotBeMovedOrCopiedInsideItself() {
        val source = temp.newFolder("draft")
        val note = source.resolve("note").also { it.writeText("unmoved") }
        val existing = source.resolve("s".repeat(150)).also { assertTrue(it.mkdir()) }
        for (destination in listOf(existing, source.resolve("n".repeat(150)).resolve("nested"))) {
            for (operation in listOf(::move, ::copy)) {
                val result = operation(source, destination)
                assertFalse(result.success)
                assertTrue(result.mayCorrectInput)
                assertEquals("unmoved", note.readText())
                assertEquals(setOf(existing.name, note.name), source.list()!!.toSet())
                assertTrue(existing.list()!!.isEmpty())
            }
        }
    }

    @Test fun targetSymlinkIntoTheSourceKeepsOriginalAfterFailedMerge() {
        val source = temp.newFolder("draft")
        val note = source.resolve("note").also { it.writeText("original") }
        val destination = temp.newFolder("published")
        Files.createSymbolicLink(destination.resolve("note").toPath(), note.toPath())
        val result = move(source, destination)
        assertFalse(result.success)
        assertEquals("original", note.readText())
        assertEquals("original", destination.resolve("note").readText())
    }

    @Test fun danglingDestinationLinkIntoTheSourceCannotBecomeAnInvalidCompletedMove() {
        val source = temp.newFolder("draft")
        val note = source.resolve("note").also { it.writeText("preserve") }
        val destination = temp.newFolder("published")
        Files.createSymbolicLink(destination.resolve("note").toPath(), source.resolve("new-file").toPath())
        val result = move(source, destination)
        assertFalse(result.success)
        assertEquals("preserve", note.readText())
        assertFalse(source.resolve("new-file").exists())
    }

    @Test fun siblingWithTheSamePrefixIsAnIndependentDestination() {
        val source = temp.newFolder("draft")
        source.resolve("note").writeText("keep")
        val destination = temp.root.resolve("draft-final")
        assertTrue(move(source, destination).success)
        assertFalse(source.exists())
        assertEquals("keep", destination.resolve("note").readText())
    }

    @Test fun directoryMoveMayUseAnIntermediateLinkToAnOutsideParent() {
        val source = temp.newFolder("source")
        source.resolve("note").writeText("original")
        val outside = temp.newFolder("outside")
        val portal = Files.createSymbolicLink(source.resolve("portal").toPath(), outside.toPath()).toFile()
        val moved = outside.resolve("moved")
        try {
            assertTrue(move(source, portal.resolve("moved")).success)
            assertEquals("original", moved.resolve("note").readText())
            assertFalse(source.exists())
        } finally {
            Files.deleteIfExists(moved.resolve("portal").toPath())
            Files.deleteIfExists(portal.toPath())
        }
    }

    @Test fun movingADirectorySymlinkRenamesTheLinkItself() {
        val actual = temp.newFolder("actual")
        val note = actual.resolve("note").also { it.writeText("unmoved") }
        val link = Files.createSymbolicLink(temp.root.resolve("link").toPath(), actual.toPath()).toFile()
        val destination = actual.resolve("renamed-link")
        try {
            assertTrue(move(link, destination).success)
            assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(destination.toPath()))
            assertEquals("unmoved", note.readText())
        } finally {
            // Remove the link to the parent before JUnit walks the fixture.
            if (Files.isSymbolicLink(destination.toPath())) Files.delete(destination.toPath())
        }
    }

    @Test fun nestedCopyFailureKeepsOriginalAndDoesNotCertifyTheMove() {
        val source = temp.newFolder("source")
        val child = source.resolve("section").also { assertTrue(it.mkdir()) }.resolve("note")
        child.writeText("only complete copy")
        val destination = temp.newFolder("destination")
        destination.resolve("section").writeText("existing file blocks a directory")
        val result = move(source, destination)
        assertTrue("The source must survive a failed child copy", child.isFile)
        assertEquals("only complete copy", child.readText())
        assertFalse(result.success)
        assertEquals("unknown", result.executionStatus)
        assertEquals("existing file blocks a directory", destination.resolve("section").readText())
    }

    @Test fun completedCopyAndFailedSourceCleanupAreSeparateFacts() {
        val parent = temp.newFolder("locked")
        val source = parent.resolve("note").also { it.writeText("copy me once") }
        val destination = temp.root.resolve("copy")
        try {
            parent.setWritable(false, false)
            assumeFalse("Requires a filesystem that enforces parent permissions", parent.canWrite())
            val result = move(source, destination)
            assertEquals("copy me once", source.readText())
            assertEquals("copy me once", destination.readText())
            assertFalse(result.success)
            assertEquals("partial", result.executionStatus)
            val receipt = JSONObject(result.result.toJson())
            assertEquals(source.path, receipt.getString("path"))
            assertEquals(destination.path, receipt.getString("destination"))
        } finally {
            parent.setWritable(true, true)
        }
    }

    @Test fun recursiveCopyReportsNestedFailuresAndStillCopiesHealthyTrees() = runBlocking {
        val source = temp.newFolder("source")
        source.resolve("section").also { assertTrue(it.mkdir()) }.resolve("note").writeText("body")
        val blocked = temp.newFolder("blocked")
        blocked.resolve("section").writeText("existing")
        suspend fun copyTo(destination: File) =
            StandardFileSystemTools(RuntimeEnvironment.getApplication()).copyFile(AITool("copy_file", listOf(
                ToolParameter("source", source.path), ToolParameter("destination", destination.path))))
        val failure = copyTo(blocked)
        assertFalse(failure.success)
        assertEquals("unknown", failure.executionStatus)
        assertEquals("existing", blocked.resolve("section").readText())
        val target = temp.root.resolve("healthy")
        assertTrue(copyTo(target).success)
        assertEquals("body", target.resolve("section/note").readText())
        assertEquals("body", source.resolve("section/note").readText())
    }

    @Test fun samePathSuccessRecordsNoChange() {
        val source = temp.newFile("same").also { it.writeText("keep") }
        val result = move(source, source)
        assertTrue(result.success)
        val receipt = JSONObject(result.result.toJson())
        assertEquals(source.path, receipt.getString("destination"))
        assertFalse(receipt.getBoolean("changed"))
        assertEquals("keep", source.readText())
    }

    @Test fun normalRenameAndMissingSourceKeepTheirOutcomes() {
        val source = temp.newFile("before").also { it.writeText("original") }
        val dest = temp.root.resolve("after")
        val result = move(source, dest)
        assertTrue(result.success)
        assertEquals(dest.path, JSONObject(result.result.toJson()).getString("destination"))
        assertFalse(source.exists())
        assertEquals("original", dest.readText())
        val missing = move(source, dest)
        assertFalse(missing.success)
        assertNotEquals("unknown", missing.executionStatus)
        assertEquals("original", dest.readText())
    }
}
