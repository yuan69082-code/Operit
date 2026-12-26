package com.ai.assistance.operit.ui.features.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.components.ChatFailureNotice
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatFailureFeedbackStore
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatFailureKind
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatFailureNoticeAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lateFailureAppearsOnlyInItsChatAndCanBeCollapsedWithoutLosingIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val failed = context.getString(R.string.chat_feedback_reply_failed)
        val show = context.getString(R.string.chat_feedback_show_detail)
        val hide = context.getString(R.string.chat_feedback_hide_detail)
        val originError = "Synthetic error in A"
        val feedback = ChatFailureFeedbackStore()
        val selected = mutableStateOf("A")
        compose.setContent {
            MaterialTheme {
                val notices by feedback.state.collectAsState()
                val chatId = selected.value
                notices[chatId]?.let { ChatFailureNotice(chatId, it) }
            }
        }
        compose.runOnIdle { selected.value = "B" }
        compose.runOnIdle { feedback.report("A", ChatFailureKind.REPLY, originError) }
        compose.onNodeWithText(failed).assertDoesNotExist()

        compose.runOnIdle { selected.value = "A" }
        compose.onNodeWithText(failed).assertIsDisplayed()
        compose.onNodeWithText(originError).assertDoesNotExist()
        compose.onNodeWithText(show).performClick()
        compose.onNodeWithText(originError).assertIsDisplayed()
        compose.onNodeWithText(hide).performClick()
        compose.onNodeWithText(originError).assertDoesNotExist()
        compose.onNodeWithText(failed).assertIsDisplayed()
    }
}
