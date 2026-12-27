package com.ai.assistance.operit.ui.features.toolbox

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.system.AndroidShellExecutor
import com.ai.assistance.operit.ui.features.toolbox.screens.shellexecutor.CommandRecord
import com.ai.assistance.operit.ui.features.toolbox.screens.shellexecutor.CommandResultHistory
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CommandResultReadingAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun bottomCollapseReturnsToSameSummaryAfterAResultIsInserted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fullOutput = (1..80).joinToString("\n") { "合成原件第 $it 行" }
        val initial = CommandRecord("合成记录", AndroidShellExecutor.CommandResult(true, fullOutput, exitCode = 0), timestamp = 1)
        val inserted = CommandRecord("合成记录", AndroidShellExecutor.CommandResult(true, "新的结果", exitCode = 0), timestamp = 1)
        val records = mutableStateOf(listOf(initial))
        var runCallbacks = 0
        compose.setContent {
            MaterialTheme { CommandResultHistory(records.value, canReExecute = true, onReExecute = { runCallbacks++ }) }
        }

        compose.onNodeWithContentDescription(context.getString(R.string.shell_executor_expand)).performClick()
        compose.onNodeWithText(fullOutput).assertExists()
        compose.runOnIdle { records.value = listOf(inserted, initial) }
        compose.onNodeWithText(context.getString(R.string.shell_executor_collapse_result)).performScrollTo().performClick()
        compose.onNodeWithText("合成原件第 1 行", substring = true).assertIsDisplayed()
        compose.onNodeWithText(fullOutput).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, runCallbacks) }
    }
}
