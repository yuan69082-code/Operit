package com.ai.assistance.operit.ui.features.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.ContactLedger
import com.ai.assistance.operit.ui.features.settings.screens.TownLedger
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TownLedgerAndroidTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun reassigningAnOpenWindowShowsOnlyTheNewAssistantAndKeepsLegacySeparate() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = fixtures.newFolder()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                instrumentation.context.getSharedPreferences("town-fixture-$name", mode)
        }
        val chat = "synthetic-contact-window"
        val oldConcern = "甲的合成牵挂"
        val legacyConcern = "未署名的合成旧事"
        ContactLedger.update(context, "synthetic-a", chat) { it.put("open", oldConcern).put("unanswered", 3) }
        CompanionStore(context).update("ledger:$chat") { it.put("open", legacyConcern) }
        val role = mutableStateOf("synthetic-a")
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides context) {
                    TownLedger(role.value, chat) {}
                }
            }
        }
        fun await(text: String) {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        }
        await(oldConcern)
        compose.onNodeWithText(legacyConcern, substring = true).assertDoesNotExist()
        compose.onNodeWithText("查看未标明助手的旧记录").performClick()
        await(legacyConcern)
        compose.runOnIdle { role.value = "synthetic-b" }
        await("这位助手在这个窗口暂无主动联系记录。")
        compose.onNodeWithText(oldConcern, substring = true).assertDoesNotExist()
        compose.onNodeWithText(legacyConcern, substring = true).assertDoesNotExist()
        compose.onNodeWithText("查看未标明助手的旧记录").performClick()
        await(legacyConcern)
    }
}
