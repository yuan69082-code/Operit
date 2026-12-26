package com.ai.assistance.operit.ui.features.chat

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.ui.features.chat.components.ChatArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatAreaLatestAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun latestStaysReachableAndFollowsTheTailOnlyAfterASuccessfulLoad() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val latestLabel = context.getString(R.string.chat_history_return_latest)
        val loadingLabel = context.getString(R.string.chat_history_opening_latest)
        val hasNewer = mutableStateOf(true)
        val loading = mutableStateOf(false)
        val following = mutableStateOf(false)
        val history = mutableStateOf(listOf(ChatMessage(sender = "user", content = "Early fixture")))
        var requests = 0
        lateinit var scrollState: LazyListState
        compose.setContent {
            MaterialTheme {
                val colors = MaterialTheme.colorScheme
                val state = rememberLazyListState()
                SideEffect { scrollState = state }
                ChatArea(
                    chatHistory = history.value,
                    currentChatId = "synthetic-latest-window",
                    scrollState = state,
                    isLoading = false,
                    enableDialogs = false,
                    userMessageColor = colors.surface,
                    aiMessageColor = colors.surface,
                    userTextColor = colors.onSurface,
                    aiTextColor = colors.onSurface,
                    systemMessageColor = colors.surface,
                    systemTextColor = colors.onSurface,
                    thinkingBackgroundColor = colors.surface,
                    thinkingTextColor = colors.onSurface,
                    modifier = Modifier.fillMaxSize(),
                    autoScrollToBottom = following.value,
                    onAutoScrollToBottomChange = { following.value = it },
                    hasNewerDisplayHistory = hasNewer.value,
                    isLoadingDisplayWindow = loading.value,
                    onShowLatestDisplayWindow = {
                        requests++
                        loading.value = true
                    },
                    locatorTarget = null,
                    onSelectLocator = {},
                    onFinishLocator = {},
                    onRevealMessageForLocator = { _, _ -> false },
                )
            }
        }

        compose.mainClock.advanceTimeBy(2_500)
        compose.onNodeWithText(latestLabel).assertIsDisplayed().performClick()
        compose.onNodeWithText(loadingLabel).assertIsNotEnabled()
        compose.runOnIdle {
            assertFalse(following.value)
            loading.value = false
        }
        compose.onNodeWithText(latestLabel).assertIsDisplayed().performClick()
        compose.runOnIdle {
            val stamp = 1000L
            history.value = List(40) { index ->
                ChatMessage(sender = "user", content = "Fixture $index", timestamp = index.toLong())
            } + listOf(
                ChatMessage(sender = "user", content = "First at same time", timestamp = stamp),
                ChatMessage(sender = "user", content = "Actual latest fixture", timestamp = stamp),
            )
            hasNewer.value = false
            loading.value = false
        }
        compose.onNodeWithText("Actual latest fixture").assertIsDisplayed()
        compose.onNodeWithText(latestLabel).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(following.value)
            assertFalse(scrollState.canScrollForward)
            assertEquals(2, requests)
            history.value = history.value + ChatMessage(sender = "user", content = "Next visible fixture")
        }
        compose.onNodeWithText("Next visible fixture").assertIsDisplayed()
        compose.runOnIdle { assertFalse(scrollState.canScrollForward) }
    }
}
