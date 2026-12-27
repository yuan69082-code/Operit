package com.ai.assistance.operit.ui.features.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.ui.features.settings.screens.ActivityNoteCard
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActivityNoteWithdrawalAndroidTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun aVisibleActivityVersionChangeRemovesWithdrawnTextFromSemantics() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = fixtures.newFolder()
        val target = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                instrumentation.context.getSharedPreferences("activity-fixture-$name", mode)
        }
        val role = "activity-ui-${UUID.randomUUID()}"
        val id = "record"
        val text = "合成随记原文"
        val store = CompanionStore(target)
        val head = store.activityWrite(role, "activity", id, "private") {
            JSONObject().put("id", id).put("parent", "private").put("owner", role)
                .put("storage_kind", "activity").put("status", "finished").put("note_preview", text)
        }
        store.activityWrite(role, "activity_part", "record:note", id) {
            JSONObject().put("id", "record:note").put("parent", id).put("owner", role)
                .put("storage_kind", "activity_part").put("kind", "note")
                .put("content", JSONObject().put("text", text))
        }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides target) {
                    ActivityNoteCard(role, head)
                }
            }
        }
        compose.onNodeWithText("展开当时的记录").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

        // Leave the head held by the parent unchanged to exercise commit invalidation.
        runBlocking { ActivityNotes.withdraw(target, ActivityNotes.Ref(role, "test-chat", id), "note") }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("一段输出已由生成修订撤回")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text).assertDoesNotExist()
        compose.onNodeWithText("收起活动记录").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("未留存可见随记。")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertDoesNotExist()
    }
}
