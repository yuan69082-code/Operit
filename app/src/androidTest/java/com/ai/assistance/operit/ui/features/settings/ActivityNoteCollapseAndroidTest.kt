package com.ai.assistance.operit.ui.features.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.ui.features.settings.screens.AutonomyDateRecords
import com.ai.assistance.operit.ui.features.settings.screens.AutonomySheet
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ActivityNoteCollapseAndroidTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun collapsingTheFourthLongActivityBringsItsOwnSummaryBackIntoView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = fixtures.newFolder()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                instrumentation.context.getSharedPreferences("activity-collapse-fixture-$name", mode)
        }
        val role = "activity-collapse-${UUID.randomUUID()}"
        val chat = "qa-offline"
        val fourthSummary = "合成活动第4张 · 纸船"
        val fourthBody = buildString {
            appendLine(fourthSummary)
            for (line in 1..30) appendLine("第${line}行 纸船经过石桥，朝芦苇荡漂去。")
            append("第4张最后一行")
        }
        val store = CompanionStore(context)
        for (number in 8 downTo 1) {
            val id = "qa-activity-0$number"
            val summary = "合成活动第${number}张 · 纸船"
            val at = 1_798_458_960_000L + (4 - number) * 60_000L
            store.activityWrite(role, "activity", id, "private") {
                JSONObject().put("id", id).put("parent", "private").put("owner", role)
                    .put("storage_kind", "activity").put("source_chat", chat)
                    .put("visibility", "user_visible_private_domain").put("activity_id", id)
                    .put("trigger", "offline").put("source", "contact").put("status", "quiet")
                    .put("message_count", 0).put("at", at).put("finished_at", at + 1_000)
                    .put("note_preview", summary).put("has_note", true)
            }
            val partId = "$id:note"
            store.activityWrite(role, "activity_part", partId, id) {
                JSONObject().put("id", partId).put("parent", id).put("owner", role)
                    .put("storage_kind", "activity_part").put("activity_id", id).put("source_chat", chat)
                    .put("visibility", "user_visible_private_domain").put("kind", "note").put("at", at)
                    .put("content", JSONObject().put("text", if (number == 4) fourthBody else summary)
                        .put("origin", "explicit_model_display_note").put("reality", "SUBJECT_EXPRESSION_NOT_EXECUTION_PROOF"))
            }
        }

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides context) {
                    AutonomySheet("当天活动与随记", onClose = {}) {
                        AutonomyDateRecords(role, LocalDate.of(2026, 12, 28), ZoneOffset.UTC)
                    }
                }
            }
        }
        val expand = "展开当时的记录"
        compose.waitUntil(10_000) { compose.onAllNodesWithText(expand).fetchSemanticsNodes().size == 8 }
        compose.onAllNodesWithText(expand)[3].performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(fourthBody).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("收起活动记录").performScrollTo().assertIsDisplayed().performClick()

        // The summary must come back without another scroll or a page-level back-to-top action.
        compose.waitUntil(10_000) { compose.onAllNodesWithText(fourthSummary).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(fourthSummary).assertIsDisplayed()
        compose.onNodeWithText("12-28 11:56:00").assertIsDisplayed()
        compose.onNodeWithText(fourthBody).assertDoesNotExist()
        compose.onNodeWithText("合成活动第1张 · 纸船").assertIsNotDisplayed()
    }
}
