package com.ai.assistance.operit.ui.features.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ai.assistance.operit.ui.features.settings.screens.ReadingArticle
import com.ai.assistance.operit.ui.features.settings.screens.ReadingBookDialog
import com.ai.assistance.operit.ui.features.settings.screens.ReadingVersionRecord
import com.ai.assistance.operit.ui.features.settings.screens.RoomPageBackToTop
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BookReadingControlsAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun returnToTopScrollsTheSameOriginalVersion() {
        val scroll = ScrollState(0)
        var dismissed = 0
        compose.setContent {
            ReadingBookDialog("合成原稿", "指定版本 v2", dismiss = { dismissed++ },
                navigationKey = "v2", scrollState = scroll) {
                repeat(70) { Text("原稿段落 ${it + 1}") }
            }
        }
        compose.onNodeWithText("原稿段落 70").performScrollTo()
        compose.runOnIdle { assertTrue(scroll.value > 0) }
        compose.onNodeWithContentDescription("回到顶部").assertIsDisplayed().performClick()
        compose.onNodeWithText("指定版本 v2").assertIsDisplayed()
        compose.onNodeWithText("原稿段落 1").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, scroll.value)
            assertEquals(0, dismissed)
        }
    }

    @Test fun foldingLongTextKeepsTheOriginalSourceActionAndAllowsReopeningTheText() {
        val body = "这一段保留准确原文。".repeat(230)
        val record = JSONObject().put("id", "article-a").put("url", "https://example.com/source").put("body", body)
        var sourceClicks = 0
        compose.setContent {
            ReadingBookDialog("合成长文", "部分正文", dismiss = {}) { size ->
                ReadingArticle(record, "测试助手", size, fetch = {}, source = { sourceClicks++ }, saveNote = {}, skip = {})
            }
        }
        compose.onNodeWithText("收起正文").performScrollTo().performClick()
        compose.onNodeWithText(body).assertDoesNotExist()
        compose.onNodeWithText("到来源继续阅读 ↗").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, sourceClicks) }
        compose.onNodeWithText("展开正文").performScrollTo().performClick()
        compose.onNodeWithText(body).assertExists()
    }

    @Test fun roomAndStudyReturnIndependentlyAfterScrollingPastTheThreshold() {
        val room = ScrollState(0)
        val study = ScrollState(0)
        val inStudy = mutableStateOf(false)
        compose.setContent {
            val scroll = if (inStudy.value) study else room
            val page = if (inStudy.value) "书房" else "房间"
            Column(Modifier.fillMaxSize()) {
                TextButton(onClick = { inStudy.value = !inStudy.value }) { Text("切换页面") }
                Column(Modifier.weight(1f).verticalScroll(scroll)) {
                    repeat(100) { Text("$page 第 ${it + 1} 行") }
                }
                RoomPageBackToTop(scroll)
            }
        }
        compose.onNodeWithText("回到顶部").assertDoesNotExist()
        compose.onNodeWithText("房间 第 100 行").performScrollTo()
        compose.onNodeWithText("回到顶部").assertIsDisplayed()
        compose.onNodeWithText("切换页面").performClick()
        compose.onNodeWithText("回到顶部").assertDoesNotExist()
        compose.onNodeWithText("书房 第 100 行").performScrollTo()
        compose.onNodeWithText("回到顶部").performClick()
        compose.runOnIdle {
            assertEquals(0, study.value)
            assertTrue(room.value > 0)
        }
        compose.onNodeWithText("切换页面").performClick()
        compose.onNodeWithText("回到顶部").performClick()
        compose.runOnIdle { assertEquals(0, room.value) }
    }

    @Test fun longVersionCanCollapseAtItsEndWhileOtherVersionsRemainVisible() {
        val progress = "第七版的真实资料。".repeat(140)
        val longVersion = JSONObject().put("revision", 7).put("recorded_at", 1)
            .put("record", JSONObject().put("progress", progress))
        val shortVersion = JSONObject().put("revision", 8).put("recorded_at", 2)
            .put("record", JSONObject().put("note", "后一版随记"))
        compose.setContent {
            ReadingBookDialog("合成变化记录", "出处保留", dismiss = {}) {
                ReadingVersionRecord(longVersion)
                ReadingVersionRecord(shortVersion)
            }
        }
        compose.onNodeWithText("学习进度：$progress").assertDoesNotExist()
        compose.onNodeWithText("展开第 7 版内容").performScrollTo().performClick()
        compose.onNodeWithText("学习进度：$progress").assertExists()
        compose.onNodeWithText("收起第 7 版内容").performScrollTo().performClick()
        compose.onNodeWithText("学习进度：$progress").assertDoesNotExist()
        compose.onNodeWithText("第 7 版", substring = true).assertExists()
        compose.onNodeWithText("助手随记：后一版随记").assertExists()
    }
}
