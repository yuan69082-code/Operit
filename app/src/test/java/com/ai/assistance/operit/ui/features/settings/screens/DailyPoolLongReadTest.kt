package com.ai.assistance.operit.ui.features.settings.screens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DailyPoolLongReadTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun closingAtTheEndKeepsTheEighthCardInView() {
        val cards = (1..12).map {
            DailyPoolCard("q$it", "2026-12-27", "第 $it 条 · 蓝伞", "下班过桥取伞。",
                "暂缓整理", "用户发言")
        }
        val expanded = mutableStateOf<String?>(null)
        compose.setContent {
            val enlarged = Density(LocalDensity.current.density, fontScale = 1.3f)
            CompositionLocalProvider(LocalDensity provides enlarged) {
                MaterialTheme {
                    Column(Modifier.size(320.dp, 500.dp).verticalScroll(rememberScrollState())) {
                        DailyPoolJournalContent(cards, expanded.value, { expanded.value = it }) {
                            Text("下班过桥去取修好的蓝伞，店家改了关门时间。🌷\n".repeat(35))
                        }
                    }
                }
            }
        }
        // The button scrolls inside its horizontal action row. Bring that row into
        // the vertical list first, then interact with the button just as before.
        val eighth = compose.onAllNodesWithText("展开详情")[7]
        eighth.onParent().performScrollTo()
        eighth.performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("收起并返回列表").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        // A second explicit scroll here would hide a jump to the first card.
        compose.onNodeWithText("第 8 条 · 蓝伞").assertIsDisplayed()
        compose.onAllNodesWithText("展开详情")[7].assertIsDisplayed()
    }
}
