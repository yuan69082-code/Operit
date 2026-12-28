package com.ai.assistance.operit.ui.features.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ai.assistance.operit.core.companion.ReadingRoom
import com.ai.assistance.operit.ui.features.settings.screens.ReadingPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReadingSourceToggleAndroidTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val fixtures = TemporaryFolder()

    @Test fun pausingFromAnOlderCardPreservesASourceEditSavedMeanwhile() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = fixtures.newFolder()
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) =
                instrumentation.context.getSharedPreferences("source-toggle-fixture-$name", mode)
        }
        val role = "synthetic-source-toggle"
        val reading = ReadingRoom(context, role)
        val id = reading.saveSource(null, "旧卡名称", "topic", "旧的公开主题", 24, true).getString("id")
        val revision = mutableLongStateOf(0L)
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalContext provides context) {
                    val scope = rememberCoroutineScope()
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ReadingPanel(role, "synthetic-chat", "测试助手", revision.longValue, "关注来源", {}, null, {}) {
                            scope.launch {
                                withContext(Dispatchers.IO) { it() }
                                revision.longValue++
                            }
                        }
                    }
                }
            }
        }
        fun await(text: String) {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        }
        await("旧卡名称")
        reading.editSource(id, "已保存的新名称", "topic", "更新后的公开主题", 48)
        compose.onNodeWithText("旧卡名称", substring = true).assertExists()
        compose.onNode(isToggleable()).performClick()
        await("已暂停关注")
        await("已保存的新名称")
        val saved = ReadingRoom(context, role).source(id)
        assertFalse(saved.getBoolean("enabled"))
        assertEquals("更新后的公开主题", saved.getString("address"))
        assertEquals(48, saved.getInt("hours"))

        compose.onNode(isToggleable()).performClick()
        await("正在关注")
        assertTrue(ReadingRoom(context, role).source(id).getBoolean("enabled"))
    }
}
