package com.ai.assistance.operit.ui.features.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.DreamNightPreset
import com.ai.assistance.operit.ui.features.settings.screens.DreamArchivePanel
import com.ai.assistance.operit.ui.features.settings.screens.DreamNightPresetPanel
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DreamArchiveReturnAndroidTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun nextDreamAcrossPageBoundaryReturnsToThePageContainingThatDream() {
        val context = fixtureContext()
        val store = CompanionStore(context)
        val role = "dream-archive-ui-${UUID.randomUUID()}"
        val time = System.currentTimeMillis()
        for (index in 1..9) {
            val id = "synthetic-$index"
            store.activityWrite(role, "dream_process", id, "private") {
                JSONObject().put("owner", role).put("id", id).put("parent", "private")
                    .put("at", time + index).put("status", "completed")
                    .put("plan", JSONObject().put("episode", index))
            }
        }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides context) {
                    Column(Modifier.verticalScroll(rememberScrollState())) { DreamArchivePanel(role) }
                }
            }
        }
        compose.onNodeWithText("完整梦境 · 档案", substring = true).performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("第2 场 · 重新抽签")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("第2 场 · 重新抽签").performScrollTo().performClick()
        compose.onNodeWithText("下一篇 ›").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("第1 场 · 重新抽签")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("‹ 返回梦境档案").performClick()
        compose.onNodeWithText("第1 场 · 重新抽签").assertIsDisplayed()
        compose.onNodeWithText("第2 场 · 重新抽签").assertDoesNotExist()
    }

    @Test fun aSavedEnabledPresetKeepsItsSummaryAndStartsCollapsed() {
        val context = fixtureContext()
        val role = "dream-preset-ui-${UUID.randomUUID()}"
        DreamNightPreset(context).save(role, null, "合成预定", "日常", "normal", "medium")
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides context) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        DreamNightPresetPanel(role)
                        DreamArchivePanel(role)
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("已有预定，展开查看详情")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("梦境次数").assertDoesNotExist()
        compose.onNodeWithText("完整梦境 · 档案", substring = true).assertIsDisplayed()
        compose.onNodeWithText("展开设置").performClick()
        compose.onNodeWithText("梦境次数").assertExists()
    }

    private fun fixtureContext(): Context {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = fixtures.newFolder()
        return object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                instrumentation.context.getSharedPreferences("dream-fixture-$name", mode)
        }
    }
}
