package com.ai.assistance.operit.ui.floating

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.util.stream.emptyStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FloatContextVisibilityTest {
    private val scope = CoroutineScope(SupervisorJob())

    @After fun cleanup() { scope.cancel() }

    private fun window(history: List<ChatMessage>) = FloatContext(
        initialMessages = history,
        initialWidth = 300.dp, initialHeight = 500.dp, ballSize = 48.dp,
        initialWindowScale = 1f, initialMode = FloatingMode.WINDOW,
        initialPreviousMode = FloatingMode.BALL, initialIsAtEdge = false,
        screenWidth = 400.dp, screenHeight = 800.dp, initialX = 0f, initialY = 0f,
        initialAttachments = emptyList(), density = Density(1f), coroutineScope = scope,
        inputProcessingState = mutableStateOf(InputProcessingState.Idle),
    )

    @Test fun openingAndUpdatingAllFloatingModesHidesWakeRecordsWithoutChangingHistory() {
        val user = ChatMessage("user", "我回来了", timestamp = 1)
        val reply = ChatMessage("ai", "等你回来", timestamp = 2)
        val wake = ChatMessage("ai", "[我刚才自己醒过一次]", timestamp = 3,
            displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)
        val history = listOf(user, reply, wake)
        val view = window(history)
        assertEquals(listOf(user, reply), view.messages)
        assertSame(reply, view.messages.last()) // Ball preview must not select the wake note.

        val hiddenPrompt = ChatMessage("user", "预测时间已到", timestamp = 4,
            displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)
        val stream = ChatMessage("ai", "正在回复", timestamp = 5, contentStream = emptyStream())
        for (mode in listOf(FloatingMode.WINDOW, FloatingMode.BALL, FloatingMode.FULLSCREEN)) {
            view.currentMode = mode
            view.messages = history + hiddenPrompt + stream
            assertEquals(listOf(user, reply, stream), view.messages)
            assertSame(stream, view.messages.last())
            assertSame(stream.contentStream, view.messages.last().contentStream)
        }
        assertEquals(listOf(user, reply, wake), history)
        assertEquals(ChatMessageDisplayMode.HIDDEN_PLACEHOLDER, history.last().displayMode)

        // Switching conversations must replace the projection and must not hide normal
        // messages just because their text mentions waking, reports or internal state.
        val other = ChatMessage("ai", wake.content, timestamp = 6)
        view.messages = listOf(other)
        assertEquals(listOf(other), view.messages)
        view.messages = listOf(wake, hiddenPrompt)
        assertTrue(view.messages.isEmpty())
    }
}
