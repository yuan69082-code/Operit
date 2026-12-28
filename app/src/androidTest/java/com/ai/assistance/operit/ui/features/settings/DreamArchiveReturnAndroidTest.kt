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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.DreamNightPreset
import com.ai.assistance.operit.ui.features.settings.screens.DreamArchivePanel
import com.ai.assistance.operit.ui.features.settings.screens.DreamNightPresetPanel
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DreamArchiveReturnAndroidTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun bothDetailTabsScrollToTopAndReturnToTheDreamAcrossThePageBoundary() {
        val context = fixtureContext()
        val store = CompanionStore(context)
        val role = "dream-archive-ui-${UUID.randomUUID()}"
        val time = System.currentTimeMillis()
        val oldestId = "synthetic-1"
        for (index in 1..9) {
            val id = "synthetic-$index"
            store.activityWrite(role, "dream_process", id, "private") {
                JSONObject().put("owner", role).put("id", id).put("parent", "private")
                    .put("at", time + index).put("status", "completed")
                    .put("plan", JSONObject().put("episode", index))
                    .apply { if (id == oldestId) put("next_step", 12) }
            }
        }
        writeLongDetail(store, role, oldestId, time)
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
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("片段摘录")).fetchSemanticsNodes().isNotEmpty() }

        val reader = compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        val returnToTop = compose.onNodeWithText("回到顶部")
        reader.performScrollToNode(hasText("场景末段"))
        returnToTop.assertIsDisplayed().assertIsEnabled()

        compose.onNodeWithText("梦醒随记").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("随记第1则", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        returnToTop.assertIsNotEnabled()
        reader.performScrollToNode(hasText("随记末段"))
        returnToTop.assertIsDisplayed().assertIsEnabled().performClick()
        returnToTop.assertIsNotEnabled()

        compose.onNodeWithText("梦中画面与经过").performClick()
        returnToTop.assertIsEnabled().performClick()
        returnToTop.assertIsNotEnabled()
        reader.performScrollToNode(hasText("场景末段"))
        compose.onNodeWithText("返回档案").assertIsDisplayed().performClick()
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

    @Test fun restoringTheSameWakingNoteUpdatesTheOpenEmptyTab() {
        val context = fixtureContext()
        val store = CompanionStore(context)
        val role = "dream-waking-ui-${UUID.randomUUID()}"
        val dreamId = "synthetic-dream"
        val noteId = "synthetic-restored-note"
        val text = "恢复后可见的合成随记。"
        val at = System.currentTimeMillis()
        store.activityWrite(role, "dream_process", dreamId, "private") {
            JSONObject().put("owner", role).put("id", dreamId).put("parent", "private")
                .put("at", at).put("status", "completed")
        }
        writeWakingNote(store, role, dreamId, noteId, text, at, withdrawn = true)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides context) { Column { DreamArchivePanel(role) } }
            }
        }
        compose.onNodeWithText("完整梦境 · 档案", substring = true).performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("参与式梦")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("参与式梦").performClick()
        compose.onNodeWithText("梦醒随记").performClick()
        val exhausted = "已查完，没有找到与这场梦关联的可见随记。"
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(exhausted)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertDoesNotExist()

        store.activityWrite(role, "waking_note", noteId, "private") { requireNotNull(it).put("withdrawn", false) }

        compose.waitUntil(10_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertIsDisplayed()
        compose.onNodeWithText(exhausted).assertDoesNotExist()
    }

    private fun writeLongDetail(store: CompanionStore, role: String, dreamId: String, at: Long) {
        repeat(12) { index ->
            val id = "$dreamId:$index"
            store.activityWrite(role, "dream_step", id, dreamId) {
                JSONObject().put("owner", role).put("id", id).put("parent", dreamId)
                    .put("at", at).put("status", "completed").put("actor", "environment")
                    .put("text", if (index == 11) "场景末段" else "合成场景 ${index + 1}。\n".repeat(8).trimEnd())
            }
        }
        for (number in 8 downTo 1) {
            val id = "synthetic-note-$number"
            val text = if (number == 8) "随记末段" else ("随记第${number}则\n" + "合成随记内容。\n".repeat(8)).trimEnd()
            writeWakingNote(store, role, dreamId, id, text, at)
        }
    }

    private fun writeWakingNote(
        store: CompanionStore, role: String, dreamId: String, id: String, text: String, at: Long, withdrawn: Boolean = false,
    ) {
        store.activityWrite(role, "waking_note", id, "private") {
            JSONObject().put("owner", role).put("id", id).put("parent", "private").put("at", at)
                .put("storage_kind", "waking_note").put("kind", "waking").put("withdrawn", withdrawn)
                .put("visibility", "user_visible_private_domain")
                .put("content", JSONObject().put("origin", "explicit_model_display_note").put("text", text))
                .put("origins", JSONArray().put(JSONObject().put("owner", role)
                    .put("kind", "dream_process").put("id", dreamId).put("version", 1)))
        }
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
