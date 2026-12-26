package com.ai.assistance.operit.ui.main.layout

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.ui.common.NavItem
import com.ai.assistance.operit.ui.main.screens.Screen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VioShellDetailAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun retainedDetailReopensThreeTimesAndRejectedNavigationStaysOnItsSource() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val about = context.getString(NavItem.About.titleResId)
        val settings = context.getString(NavItem.Settings.titleResId)
        val requests = mutableListOf<Screen>()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalChatNavigation provides ChatNavigationState()) {
                    VioShell(
                        currentScreen = Screen.About,
                        navItems = listOf(NavItem.About, NavItem.Settings),
                        pluginEntries = emptyList(),
                        onOpenScreen = { requests.add(it) },
                        onOpenPlugin = {},
                        isNetworkAvailable = true,
                        networkType = "Fixture",
                        canGoBack = false,
                    ) { back ->
                        TextButton(onClick = { back?.invoke() }) { Text("Leave fixture detail") }
                    }
                }
            }
        }

        repeat(3) {
            compose.onNodeWithText("Leave fixture detail").performClick()
            compose.onNodeWithText(about).performClick()
            compose.onNodeWithText("Leave fixture detail").assertIsDisplayed()
        }
        compose.onNodeWithText("Leave fixture detail").performClick()
        compose.onNodeWithText(settings).performClick()
        compose.onNodeWithText(settings).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(Screen.Settings), requests) }
    }
}
