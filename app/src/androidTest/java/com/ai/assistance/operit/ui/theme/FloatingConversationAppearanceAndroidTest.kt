package com.ai.assistance.operit.ui.theme

import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.ThemePreferenceSnapshot
import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.ui.features.chat.components.rememberChatMessageHeightMemory
import com.ai.assistance.operit.ui.floating.ui.window.components.FloatingThemedMessage
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FloatingConversationAppearanceAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun serviceContextRendersChatSkinAndLiveChangesPreserveContent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val serviceView = View(app) // Deliberately has no Activity window.
        val values = ThemePreferenceValues.defaultVisual()
            .withString("chat_style", UserPreferencesManager.CHAT_STYLE_BUBBLE)
            .withBoolean("use_system_theme", false)
            .withBoolean("bubble_show_avatar", false)
            .withInt("bubble_user_bubble_color", 0xFFF6E4CD.toInt())
        val snapshot = mutableStateOf(ThemePreferenceSnapshot("character_card", "floating-owner", values))
        val message = ChatMessage("user", "小窗里的消息", timestamp = 1)
        var marker: Any? = null
        compose.setContent {
            CompositionLocalProvider(LocalContext provides app, LocalView provides serviceView) {
                OperitTheme(conversationSnapshot = snapshot.value, styleSystemWindow = false) {
                    val identity = remember { Any() }
                    SideEffect { marker = identity }
                    Column {
                        Text("font:${LocalThemePreferenceSnapshot.current.fontScale}")
                        FloatingThemedMessage(message, rememberChatMessageHeightMemory(listOf(message)))
                    }
                }
            }
        }
        compose.onNodeWithText("小窗里的消息").assertIsDisplayed()
        val original = marker
        compose.runOnIdle {
            snapshot.value = snapshot.value.copy(values = values.withFloat("font_scale", 1.2f))
        }
        compose.onNodeWithText("font:1.2").assertIsDisplayed()
        compose.onNodeWithText("小窗里的消息").assertIsDisplayed()
        compose.runOnIdle { assertSame(original, marker) }
    }
}
