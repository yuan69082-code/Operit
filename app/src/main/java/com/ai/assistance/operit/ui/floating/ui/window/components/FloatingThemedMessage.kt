package com.ai.assistance.operit.ui.floating.ui.window.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.ThemePreferenceSnapshot
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.ui.features.chat.components.ChatMessageHeightMemory
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleImageStyleConfig
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleStyleChatMessage
import com.ai.assistance.operit.ui.features.chat.components.style.cursor.CursorStyleChatMessage
import com.ai.assistance.operit.ui.theme.LocalThemePreferenceSnapshot
import com.ai.assistance.operit.ui.theme.getTextColorForBackground

/** The regular message components also own avatars, custom fonts, markdown and live streams. */
@Composable
fun FloatingThemedMessage(message: ChatMessage, heightMemory: ChatMessageHeightMemory) {
    val theme = LocalThemePreferenceSnapshot.current
    val colors = MaterialTheme.colorScheme
    val bubble = theme.chatStyle == UserPreferencesManager.CHAT_STYLE_BUBBLE
    val userColor = when {
        bubble -> theme.bubbleUserBubbleColor?.let(::Color) ?: colors.primaryContainer
        theme.cursorUserBubbleFollowTheme -> colors.primaryContainer
        else -> theme.cursorUserBubbleColor?.let(::Color) ?: colors.primaryContainer
    }
    val aiColor = if (bubble) theme.bubbleAiBubbleColor?.let(::Color) ?: colors.surface else colors.surface
    val userText = when {
        !bubble && theme.cursorUserBubbleFollowTheme -> colors.onPrimaryContainer
        bubble && theme.bubbleUserTextColor != null -> Color(requireNotNull(theme.bubbleUserTextColor))
        else -> getTextColorForBackground(userColor.copy(alpha = 1f))
    }
    val aiText = if (bubble) theme.bubbleAiTextColor?.let(::Color)
        ?: getTextColorForBackground(aiColor.copy(alpha = 1f)) else colors.onSurface
    if (bubble) {
        BubbleStyleChatMessage(
            message = message,
            userMessageColor = userColor, aiMessageColor = aiColor,
            userTextColor = userText, aiTextColor = aiText,
            systemMessageColor = colors.surfaceVariant, systemTextColor = colors.onSurfaceVariant,
            userMessageLiquidGlassEnabled = theme.bubbleUserBubbleLiquidGlass && !theme.bubbleUserBubbleWaterGlass,
            userMessageWaterGlassEnabled = theme.bubbleUserBubbleWaterGlass,
            aiMessageLiquidGlassEnabled = theme.bubbleAiBubbleLiquidGlass && !theme.bubbleAiBubbleWaterGlass,
            aiMessageWaterGlassEnabled = theme.bubbleAiBubbleWaterGlass,
            userBubbleImageStyle = remember(theme) { theme.bubbleImageStyle(user = true) },
            aiBubbleImageStyle = remember(theme) { theme.bubbleImageStyle(user = false) },
            bubbleUserRoundedCornersEnabled = theme.bubbleUserRoundedCornersEnabled,
            bubbleAiRoundedCornersEnabled = theme.bubbleAiRoundedCornersEnabled,
            bubbleUserContentPaddingLeft = theme.bubbleUserContentPaddingLeft,
            bubbleUserContentPaddingRight = theme.bubbleUserContentPaddingRight,
            bubbleAiContentPaddingLeft = theme.bubbleAiContentPaddingLeft,
            bubbleAiContentPaddingRight = theme.bubbleAiContentPaddingRight,
            heightMemory = heightMemory,
            // Android overlay services cannot host Activity dialogs.
            enableDialogs = false,
        )
    } else {
        CursorStyleChatMessage(
            message = message,
            userMessageColor = userColor, aiMessageColor = aiColor,
            userTextColor = userText, aiTextColor = aiText,
            systemMessageColor = colors.surfaceVariant, systemTextColor = colors.onSurfaceVariant,
            thinkingBackgroundColor = colors.surfaceVariant.copy(alpha = 0.7f),
            thinkingTextColor = colors.onSurfaceVariant,
            userMessageLiquidGlassEnabled = theme.cursorUserBubbleLiquidGlass && !theme.cursorUserBubbleWaterGlass,
            userMessageWaterGlassEnabled = theme.cursorUserBubbleWaterGlass,
            heightMemory = heightMemory,
            enableDialogs = false,
        )
    }
}

private fun ThemePreferenceSnapshot.bubbleImageStyle(user: Boolean): BubbleImageStyleConfig? {
    val enabled = if (user) bubbleUserUseImage else bubbleAiUseImage
    val uri = if (user) bubbleUserImageUri else bubbleAiImageUri
    val glass = if (user) bubbleUserBubbleLiquidGlass || bubbleUserBubbleWaterGlass
        else bubbleAiBubbleLiquidGlass || bubbleAiBubbleWaterGlass
    if (!enabled || uri.isNullOrBlank() || glass) return null
    return if (user) BubbleImageStyleConfig(
        imageUri = uri, cropLeftRatio = bubbleUserImageCropLeft, cropTopRatio = bubbleUserImageCropTop,
        cropRightRatio = bubbleUserImageCropRight, cropBottomRatio = bubbleUserImageCropBottom,
        repeatXStartRatio = bubbleUserImageRepeatStart, repeatXEndRatio = bubbleUserImageRepeatEnd,
        repeatYStartRatio = bubbleUserImageRepeatYStart, repeatYEndRatio = bubbleUserImageRepeatYEnd,
        imageScale = bubbleUserImageScale, renderMode = bubbleImageRenderMode,
    ) else BubbleImageStyleConfig(
        imageUri = uri, cropLeftRatio = bubbleAiImageCropLeft, cropTopRatio = bubbleAiImageCropTop,
        cropRightRatio = bubbleAiImageCropRight, cropBottomRatio = bubbleAiImageCropBottom,
        repeatXStartRatio = bubbleAiImageRepeatStart, repeatXEndRatio = bubbleAiImageRepeatEnd,
        repeatYStartRatio = bubbleAiImageRepeatYStart, repeatYEndRatio = bubbleAiImageRepeatYEnd,
        imageScale = bubbleAiImageScale, renderMode = bubbleImageRenderMode,
    )
}
