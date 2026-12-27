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
import java.util.concurrent.CopyOnWriteArrayList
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

    @Test(timeout = 120_000)
    fun writesKeepSeparateRunningAndFinalStatesAndExpandTheReceivedTextLocally() {
        val context = compose.activity
        val groups = getFinalToolTestGroups(context).mapNotNull { group ->
            val writes = group.tests.filter { it.id == "write_file" }
            if (writes.isEmpty()) null else group.copy(tests = writes)
        }
        val (small, large) = groups.flatMap { it.tests }
        assertEquals(context.getString(R.string.create_text_file), small.name)
        assertEquals(context.getString(R.string.write_large_file_test), large.name)
        val calls = CopyOnWriteArrayList<AITool>()
        val largeStarted = CountDownLatch(1)
        val finishLarge = CountDownLatch(1)
        val smallText = "创建完成"
        val largeError = "说明\n".repeat(350) + "原样保留的最后一个诊断"
        compose.setContent {
            MaterialTheme {
                ToolTesterContent(groups) { tool ->
                    calls += tool
                    if (tool.parameters == small.parameters) {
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
        assertEquals(listOf(AITool("write_file", small.parameters), AITool("write_file", large.parameters)), calls.toList())
    }
}
