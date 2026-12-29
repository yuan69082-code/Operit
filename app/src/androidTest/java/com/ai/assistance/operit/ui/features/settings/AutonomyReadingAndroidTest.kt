package com.ai.assistance.operit.ui.features.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ai.assistance.operit.ui.features.settings.screens.AutonomyDateControls
import com.ai.assistance.operit.ui.features.settings.screens.AutonomySheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class AutonomyReadingAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun todayRemainsReachableAtLargerFontWhenThereIsNoDaySnapshot() {
        val selected = mutableStateOf<LocalDate?>(LocalDate.of(2025, 11, 2))
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                    Column(Modifier.fillMaxWidth()) {
                        AutonomyDateControls(selected.value, calendarOpen = false,
                            onDate = { selected.value = it }, onCalendar = {})
                        Text("日程暂时未能读取")
                    }
                }
            }
        }
        compose.onNodeWithText("下一天").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(LocalDate.of(2025, 11, 3), selected.value) }
        compose.onNodeWithText("今天").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(null, selected.value) }
        compose.onNodeWithText("今天").assertIsDisplayed().assertIsEnabled()
    }

    @Test fun longPageKeepsNavigationAndAVisibleCloseAction() {
        val open = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (open.value) AutonomySheet("合成长详情", onClose = { open.value = false },
                    headerActions = { Text("固定的下一张入口") }) {
                    repeat(65) { Text("记录第 ${it + 1} 段") }
                }
            }
        }
        compose.onNodeWithText("记录第 65 段").performScrollTo()
        compose.onNodeWithText("固定的下一张入口").assertIsDisplayed()
        compose.onNodeWithText("回到顶部").assertIsDisplayed().performClick()
        compose.onNodeWithText("记录第 1 段").assertIsDisplayed()
        compose.onNodeWithText("记录第 65 段").performScrollTo()
        compose.onNodeWithText("关闭详情").assertIsDisplayed().performClick()
        compose.runOnIdle { assertFalse(open.value) }
    }
}
