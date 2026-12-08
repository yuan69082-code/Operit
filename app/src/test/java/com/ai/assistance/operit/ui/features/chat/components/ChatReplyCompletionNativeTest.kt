package com.ai.assistance.operit.ui.features.chat.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.ThemePreferenceSnapshot
import com.ai.assistance.operit.data.preferences.ThemePreferenceValues
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleAiMessageComposable
import com.ai.assistance.operit.ui.theme.OperitTheme
import com.ai.assistance.operit.util.stream.share
import com.ai.assistance.operit.util.stream.stream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real chat list, bubble and Markdown lifecycle; no model or network call.
 * This exercises the reported transition, not a reproduction of the user's truncated stack. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ChatReplyCompletionNativeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test(timeout = 120_000) fun visibleReplyCanCompleteAfterItsStreamingBubbleWasReused() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val chunks = Channel<String>(Channel.UNLIMITED)
        val transport = stream<String> { for (chunk in chunks) emit(chunk) }
            .share(scope, replay = Int.MAX_VALUE)
        val history = (1L..20L).map { ChatMessage("user", "History $it", timestamp = it) }
        val messages = mutableStateOf(history + ChatMessage("ai", timestamp = 30L, contentStream = transport))
        val snapshot = ThemePreferenceSnapshot("character_card", "reply-layout-test",
            ThemePreferenceValues.defaultVisual().withBoolean("bubble_show_avatar", false))
        try {
            compose.setContent {
                OperitTheme(conversationSnapshot = snapshot, styleSystemWindow = false) {
                    ChatMessageLazyList(messages.value, "reply-layout-test", rememberLazyListState(),
                        Modifier.size(360.dp, 600.dp).testTag("list"), header = {}, footer = {}) { _, message ->
                        if (message.sender == "ai") {
                            Box(Modifier.testTag("reply")) {
                                BubbleAiMessageComposable(message,
                                    backgroundColor = MaterialTheme.colorScheme.surface,
                                    textColor = MaterialTheme.colorScheme.onSurface)
                            }
                        } else {
                            Text(message.content, Modifier.height(64.dp))
                        }
                    }
                }
            }
            compose.onNodeWithTag("list").performScrollToIndex(messages.value.size)
            chunks.trySend("First line.\n\nFinal reply").getOrThrow()
            compose.waitUntil(20_000) {
                compose.onAllNodes(hasContentDescription("First line.", substring = true),
                    useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            repeat(3) {
                compose.onNodeWithTag("list").performScrollToIndex(1)
                compose.onNodeWithTag("list").performScrollToIndex(messages.value.size)
                compose.onNodeWithTag("reply").assertIsDisplayed()
            }
            // Match completion replacing the live message while a visible bubble is laid out.
            compose.runOnIdle {
                chunks.trySend(" after completion.").getOrThrow()
                chunks.close()
                messages.value = history + ChatMessage("ai", "First line.\n\nFinal reply after completion.", timestamp = 30L)
            }
            compose.waitUntil(20_000) {
                compose.onAllNodes(hasContentDescription("Final reply after completion.", substring = true),
                    useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("reply").assertIsDisplayed()
            compose.onNodeWithTag("list").performScrollToIndex(1)
            compose.onNodeWithTag("list").performScrollToIndex(messages.value.size)
            compose.onNodeWithTag("reply").assertIsDisplayed()
        } finally {
            chunks.close()
            scope.cancel()
        }
    }
}
