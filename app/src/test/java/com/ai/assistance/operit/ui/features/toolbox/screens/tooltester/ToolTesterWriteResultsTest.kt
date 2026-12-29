package com.ai.assistance.operit.ui.features.toolbox.screens.tooltester

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ToolTesterWriteResultsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun catalogUsesOnlyTheCurrentWorkspaceForLocalFilesAndUpload() {
        val context = compose.activity
        val run = ToolTestWorkspace(context.cacheDir)
        val tests = getFinalToolTestGroups(context, run.directory).flatMap { it.tests }
        val root = run.directory.toPath()
        val paths = tests.flatMap { it.parameters }.filter { it.name in setOf("path", "source", "destination") }
        org.junit.Assert.assertTrue(paths.all { File(it.value).toPath().startsWith(root) })
        fun parameters(id: String) = tests.single { it.id == id }.parameters.associate { it.name to it.value }
        val upload = org.json.JSONArray(parameters("multipart_request").getValue("files")).getJSONObject(0)
        assertEquals(root.resolve("files/test_file.txt").toString(), upload.getString("file_path"))
        val archive = parameters("zip_files")
        org.junit.Assert.assertFalse(File(archive.getValue("destination")).toPath().startsWith(File(archive.getValue("source")).toPath()))
        assertEquals(mapOf("path" to root.toString(), "recursive" to "false"), parameters("delete_file"))
        org.junit.Assert.assertFalse(run.directory.exists())
    }

    @Test(timeout = 120_000)
    fun writesKeepSeparateRunningAndFinalStatesAndExpandTheReceivedTextLocally() {
        val context = compose.activity
        fun writeGroups(directory: File) = getFinalToolTestGroups(context, directory).mapNotNull { group ->
            val writes = group.tests.filter { it.id == "write_file" }
            if (writes.isEmpty()) null else group.copy(tests = writes)
        }
        val (small, large) = writeGroups(context.cacheDir).flatMap { it.tests }
        val activeWrites = AtomicReference<List<ToolTest>>()
        assertEquals(context.getString(R.string.create_text_file), small.name)
        assertEquals(context.getString(R.string.write_large_file_test), large.name)
        val calls = CopyOnWriteArrayList<AITool>()
        val largeStarted = CountDownLatch(1)
        val finishLarge = CountDownLatch(1)
        val smallText = "创建完成"
        val largeError = "说明\n".repeat(350) + "原样保留的最后一个诊断"
        compose.setContent {
            MaterialTheme {
                ToolTesterContent({ directory ->
                    writeGroups(directory).also { groups -> activeWrites.set(groups.flatMap { it.tests }) }
                }) { tool ->
                    calls += tool
                    if (tool.parameters == activeWrites.get().first().parameters) {
                        ToolResult(tool.name, true, StringResultData(smallText))
                    } else {
                        largeStarted.countDown()
                        check(finishLarge.await(60, TimeUnit.SECONDS))
                        ToolResult(tool.name, false, StringResultData(""), largeError)
                    }
                }
            }
        }
        fun click(label: Int) = compose.onNodeWithText(context.getString(label)).performScrollTo().performClick()
        try {
            click(R.string.start_comprehensive_test)
            compose.waitUntil(10_000) { largeStarted.count == 0L }
            compose.onNodeWithText(small.name).performClick()
            compose.onNodeWithText(smallText).assertExists()
            compose.onNodeWithText(context.getString(R.string.retest)).assertIsEnabled()
            click(R.string.close)
            compose.onNodeWithText(large.name).performClick()
            compose.onNodeWithText(context.getString(R.string.retest)).assertIsNotEnabled()
        } finally {
            finishLarge.countDown()
        }

        val expand = context.getString(R.string.test_result_expand)
        val collapse = context.getString(R.string.test_result_collapse)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasContentDescription(expand)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(expand).performScrollTo().performClick()
        compose.onNodeWithText(largeError).assertExists()
        compose.onNodeWithContentDescription(collapse).performScrollTo().performClick()
        compose.onNodeWithContentDescription(expand).assertExists()
        click(R.string.close)
        compose.onNodeWithText(small.name).performClick()
        compose.onNodeWithText(smallText).assertExists()
        compose.onNodeWithContentDescription(expand).assertDoesNotExist()
        assertEquals(activeWrites.get().map { AITool("write_file", it.parameters) }, calls.toList())
    }
}
