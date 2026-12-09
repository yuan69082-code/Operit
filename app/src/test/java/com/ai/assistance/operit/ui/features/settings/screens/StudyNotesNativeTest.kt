package com.ai.assistance.operit.ui.features.settings.screens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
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
class StudyNotesNativeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun note(id: String) = JSONObject().put("id", id).put("author", "assistant").put("font", "serif")
        .put("color", "#123456").put("text", id).put("lines", JSONArray()).put("photos", JSONArray())

    @Test(timeout = 120_000) fun offscreenCommentsStayUnreadUntilTheyAreActuallyViewed() {
        val seen = mutableSetOf<String>()
        compose.setContent {
            MaterialTheme {
                Column(Modifier.size(340.dp, 240.dp).verticalScroll(rememberScrollState())) {
                    StudyNote(note("first"), "沈知屿", replyName = "你", unread = true, seen = { seen.add(it) })
                    Spacer(Modifier.height(1000.dp))
                    StudyNote(note("last"), "沈知屿", unread = true, seen = { seen.add(it) })
                }
            }
        }
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue("Visible reply should become read", "first" in seen)
            assertFalse("Composition alone must not clear an offscreen red dot", "last" in seen)
        }
        compose.onNodeWithText("沈知屿 回复 你：").assertExists()
        compose.onNodeWithText("last").performScrollTo()
        compose.mainClock.advanceTimeBy(800)
        compose.waitForIdle()
        compose.runOnIdle { assertTrue("last" in seen) }
    }
}
