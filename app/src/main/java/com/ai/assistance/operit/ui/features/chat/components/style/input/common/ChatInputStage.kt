package com.ai.assistance.operit.ui.features.chat.components.style.input.common

import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.InputProcessingState

internal data class ChatInputStage(
    val message: String,
    val color: Color,
    val fraction: Float? = null,
)

@Composable
internal fun chatInputStage(state: InputProcessingState): ChatInputStage? {
    val colors = MaterialTheme.colorScheme
    return when (state) {
        InputProcessingState.Idle, InputProcessingState.Completed, is InputProcessingState.Error -> null
        is InputProcessingState.Processing -> ChatInputStage(state.message, colors.primary)
        is InputProcessingState.Connecting -> ChatInputStage(state.message, colors.tertiary)
        is InputProcessingState.Receiving -> ChatInputStage(state.message, colors.secondary)
        is InputProcessingState.Summarizing -> ChatInputStage(state.message, colors.tertiary)
        is InputProcessingState.ExecutingPlan -> ChatInputStage(state.message, colors.primary)
        is InputProcessingState.ExecutingTool -> ChatInputStage(
            message = stringResource(R.string.executing_tool, state.toolName),
            color = colors.secondary,
        )
        is InputProcessingState.ProcessingToolResult -> ChatInputStage(
            message = stringResource(R.string.processing_tool_result, state.toolName),
            color = colors.tertiary.copy(alpha = 0.8f),
        )
        is InputProcessingState.ToolProgress -> ChatInputStage(
            message = if (state.message.isNotBlank()) state.message else stringResource(R.string.executing_tool, state.toolName),
            color = colors.secondary,
            // Only the current conversation's state can report a measured fraction.
            fraction = state.progress.takeIf { it in 0f..1f },
        )
    }
}

@Composable
internal fun ChatInputStage.LinearIndicator(modifier: Modifier = Modifier) {
    val trackColor = color.copy(alpha = 0.2f)
    if (fraction == null) {
        LinearProgressIndicator(modifier = modifier, color = color, trackColor = trackColor)
    } else {
        LinearProgressIndicator(progress = { fraction }, modifier = modifier, color = color, trackColor = trackColor)
    }
}

@Composable
internal fun ChatInputStage.CircularIndicator(modifier: Modifier = Modifier) {
    val trackColor = color.copy(alpha = 0.2f)
    if (fraction == null) {
        CircularProgressIndicator(modifier = modifier, color = color, trackColor = trackColor, strokeWidth = 2.dp)
    } else {
        CircularProgressIndicator(
            progress = { fraction },
            modifier = modifier,
            color = color,
            trackColor = trackColor,
            strokeWidth = 2.dp,
        )
    }
}
