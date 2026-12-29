package com.ai.assistance.operit.core.tools.defaultTool.debugger

import com.ai.assistance.operit.core.tools.system.AndroidShellExecutor.CommandResult
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DebuggerFileWriteTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var staging: File

    @Before fun setUp() {
        assumeTrue(File("/bin/sh").canExecute())
        staging = temp.newFolder("test shell scratch")
    }

    private fun runShell(command: String): CommandResult {
        val process = ProcessBuilder("/bin/sh", "-e", "-c", command).start()
        if (!process.waitFor(4, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Synthetic shell command did not finish")
        }
        return CommandResult(
            process.exitValue() == 0,
            process.inputStream.bufferedReader().use { it.readText() },
            process.errorStream.bufferedReader().use { it.readText() },
            process.exitValue()
        )
    }

    @Test fun secondChunkFailurePreservesOriginalForAppendAndOverwrite() = runBlocking {
        val target = temp.newFile("ordinary.txt")
        for ((append, size) in listOf(true to 25_000, false to 33_000)) {
            target.writeText("KEEP-0123456789")
            var chunks = 0
            val writer = DebuggerFileWrite({ command ->
                if (command.contains("| base64 -d") && ++chunks == 2) {
                    CommandResult(false, "", "synthetic chunk failure", 1)
                } else runShell(command)
            }, staging)
            val result = writer.write("write_file", target.path, "x".repeat(size), append, false)
            assertFalse(result.success)
            assertEquals("KEEP-0123456789", target.readText())
            assertEquals(2, chunks)
            assertTrue(staging.listFiles()!!.isEmpty())
        }
    }

    @Test fun lostFinalReceiptKeepsOneAppendAndReportsUnknown() = runBlocking {
        val target = temp.newFile("existing's file")
        target.writeText("before")
        var commits = 0
        val writer = DebuggerFileWrite({ command ->
            val result = runShell(command)
            if (command.contains("printf written")) {
                commits++
                CommandResult(false, "", "synthetic transport loss")
            } else result
        }, staging)
        val result = writer.write("write_file", target.path, "after", true, false)
        assertEquals("unknown", result.executionStatus)
        assertFalse(result.success)
        assertEquals("beforeafter", target.readText())
        assertEquals(1, commits)
        assertTrue(staging.listFiles()!!.isEmpty())
    }

    @Test fun exclusiveCreateKeepsExistingObjectsAndHasOneConcurrentWinner() = runBlocking {
        val writer = DebuggerFileWrite(::runShell, staging)
        val target = File(temp.root, "target's file")
        repeat(12) {
            val choices = listOf("first", "second").map { text ->
                async(Dispatchers.IO) { text to writer.write("write_file", target.path, text, true, true) }
            }.awaitAll()
            assertEquals(choices.single { it.second.success }.first, target.readText())
            assertTrue(target.delete())
        }
        val link = File(temp.root, "dangling")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertFalse(writer.write("write_file", link.path, "new", false, true).success)
        assertFalse(target.exists())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(writer.write("write_file", target.path, "", false, true).success)
        assertEquals(0L, target.length())
        assertTrue(staging.listFiles()!!.isEmpty())
    }
}
