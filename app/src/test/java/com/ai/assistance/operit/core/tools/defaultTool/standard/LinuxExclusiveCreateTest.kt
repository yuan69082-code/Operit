package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.FileOperationData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.terminal.provider.filesystem.FileSystemProvider
import com.ai.assistance.operit.terminal.provider.filesystem.LocalFileSystemProvider
import com.ai.assistance.operit.util.PathMapper
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LinuxExclusiveCreateTest {
    private lateinit var tools: LinuxFileSystemTools
    private lateinit var selected: FileSystemProvider
    private lateinit var folder: File

    @Before fun setUp() {
        val context = RuntimeEnvironment.getApplication() as Application
        selected = LocalFileSystemProvider(context)
        // Isolate backend selection: TerminalManager starts a terminal session on construction.
        tools = Mockito.mock(LinuxFileSystemTools::class.java, Mockito.withSettings().useConstructor(context)
            .defaultAnswer { call ->
                if (call.method.name == "getLinuxFileSystem") selected else call.callRealMethod()
            })
        val root = File(PathMapper.mapLinuxPath(context, "/root")).toPath()
        folder = Files.createTempDirectory(Files.createDirectories(root), "create-test").toFile()
    }

    @After fun cleanUp() { folder.deleteRecursively() }

    private suspend fun write(name: String, content: String, vararg options: Pair<String, String>) =
        tools.writeFile(AITool("write_file", listOf(
            ToolParameter("path", "~/${folder.name}/$name"), ToolParameter("content", content)
        ) + options.map { ToolParameter(it.first, it.second) }))

    @Test fun existingEmptyAndNonemptyFilesSurviveWhileExplicitSavesStillWork() = runBlocking {
        val flag = "create_only" to "true"
        for ((name, original) in listOf("empty" to "", "已有'草稿" to "原文")) {
            val file = folder.resolve(name).apply { writeText(original) }
            val attempted = write(name, if (original.isEmpty()) "replacement" else "", flag)
            assertFalse(attempted.success)
            assertEquals(false, (attempted.result as FileOperationData).changed)
            assertEquals(original, file.readText())
            assertFalse(write(name, "more", flag, "append" to "true").success)
            assertEquals(original, file.readText())
            assertTrue(write(name, "保存", "create_only" to "false").success)
            assertTrue(write(name, "成功", "append" to "true").success)
            assertEquals("保存成功", file.readText())
        }
        assertTrue(write("zero", "", flag).success)
        assertTrue(folder.resolve("zero").isFile)
        assertEquals(0L, folder.resolve("zero").length())
    }

    @Test fun competingCreatesHaveOneWinnerAndPreserveItsCompleteContents() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val attempts = (1..8).map { index ->
            async(Dispatchers.IO) {
                val content = "草稿$index".repeat(400)
                gate.await()
                content to write("nested/竞稿", content, "create_only" to "true")
            }
        }
        gate.complete(Unit)
        val results = attempts.awaitAll()
        val (content, winner) = results.single { it.second.success }
        val receipt = winner.result as FileOperationData
        assertEquals(true, receipt.changed)
        assertEquals("~/${folder.name}/nested/竞稿", receipt.destination)
        assertEquals(content, folder.resolve("nested/竞稿").readText())
        assertTrue(results.filterNot { it.second.success }.all { (it.second.result as FileOperationData).changed == false })
    }

    @Test fun malformedFlagsAndAnOccupiedSymlinkCannotCreateFiles() = runBlocking {
        for (flags in listOf(
            arrayOf("create_only" to "yes"), arrayOf("create_only" to "true", "create_only" to "false")
        )) {
            assertTrue(write("invalid", "data", *flags).mayCorrectInput)
            assertFalse(folder.resolve("invalid").exists())
        }
        val target = folder.resolve("absent")
        val link = Files.createSymbolicLink(folder.resolve("alias").toPath(), target.toPath())
        try {
            assertFalse(write("alias", "new", "create_only" to "true").success)
            assertTrue(Files.isSymbolicLink(link))
            assertFalse(target.exists())
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test fun aRemoteProviderReceivesOnlyOrdinarySaves() = runBlocking {
        val remote = Mockito.mock(FileSystemProvider::class.java)
        selected = remote
        val rejected = write("remote", "", "create_only" to "true")
        assertFalse(rejected.success)
        assertEquals(false, (rejected.result as FileOperationData).changed)
        Mockito.verifyNoInteractions(remote)

        val guest = "~/${folder.name}/remote"
        Mockito.`when`(remote.writeFile(guest, "保存", false)).thenReturn(FileSystemProvider.OperationResult(true))
        assertTrue(write("remote", "保存", "create_only" to "false").success)
        Mockito.verify(remote).writeFile(guest, "保存", false)
        assertFalse(folder.resolve("remote").exists())
    }
}
