package com.ai.assistance.operit.ui.features.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.CircularIndicator
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.LinearIndicator
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.chatInputStage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatInputStageAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun bothIndicatorsReportOnlyMeasuredProgress() {
        val state = mutableStateOf<InputProcessingState>(InputProcessingState.Connecting("Waiting for the provider"))
        compose.setContent {
            MaterialTheme {
                chatInputStage(state.value)?.let { stage ->
                    Column {
                        Text(stage.message)
                        stage.LinearIndicator(Modifier.testTag("linear stage"))
                        stage.CircularIndicator(Modifier.testTag("circular stage"))
                    }
                }
            }
        }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val unknownStages = listOf(
            InputProcessingState.Connecting("Waiting for the provider") to "Waiting for the provider",
            InputProcessingState.Receiving("Receiving the reply") to "Receiving the reply",
            InputProcessingState.Processing("Saving the reply") to "Saving the reply",
            InputProcessingState.Summarizing("Summarizing the conversation") to "Summarizing the conversation",
            InputProcessingState.ExecutingTool("search") to context.getString(R.string.executing_tool, "search"),
            InputProcessingState.ProcessingToolResult("search") to context.getString(R.string.processing_tool_result, "search"),
            InputProcessingState.ToolProgress("search", Float.NaN, "Unknown tool progress") to "Unknown tool progress",
        )
        for ((stage, message) in unknownStages) {
            compose.runOnIdle { state.value = stage }
            compose.onNodeWithText(message).assertIsDisplayed()
            assertProgress(ProgressBarRangeInfo.Indeterminate)
        }

        compose.runOnIdle { state.value = InputProcessingState.ToolProgress("search", 0.4f, "Searching") }
        compose.onNodeWithText("Searching").assertIsDisplayed()
        assertProgress(ProgressBarRangeInfo(0.4f, 0f..1f))

        for (terminal in listOf(InputProcessingState.Completed, InputProcessingState.Error("Failed"), InputProcessingState.Idle)) {
            compose.runOnIdle { state.value = terminal }
            compose.onNodeWithTag("linear stage").assertDoesNotExist()
            compose.onNodeWithTag("circular stage").assertDoesNotExist()
        }
    }

    private fun assertProgress(progress: ProgressBarRangeInfo) {
        val expected = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, progress)
        compose.onNodeWithTag("linear stage").assert(expected)
        compose.onNodeWithTag("circular stage").assert(expected)
    }
}
