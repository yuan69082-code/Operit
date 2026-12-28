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
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ai.assistance.operit.ui.features.settings.screens.ReadingArticle
import com.ai.assistance.operit.ui.features.settings.screens.BookshelfLayer
import com.ai.assistance.operit.ui.features.settings.screens.ReadingBookDialog
import com.ai.assistance.operit.ui.features.settings.screens.ReadingVersionRecord
import com.ai.assistance.operit.ui.features.settings.screens.ReadingVersionPages
import com.ai.assistance.operit.ui.features.settings.screens.RoomPageBackToTop
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
        val body = "文".repeat(1_999)
        val note = "记".repeat(6_000)
        val record = JSONObject().put("id", "article-a").put("url", "https://example.com/source").put("body", body).put("note", note)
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
        compose.onNodeWithText("收起助手随记").performScrollTo().performClick()
        compose.onNodeWithText(note).assertDoesNotExist()
        compose.onNodeWithText("展开助手随记").performScrollTo().performClick()
        compose.onNodeWithText(note).assertExists()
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
        val progress = "字\n".repeat(400)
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
        compose.onNodeWithText("第 7 版 ·", substring = true).assertExists()
        compose.onNodeWithText("助手随记：后一版随记").assertExists()
    }

    @Test fun failedHistoryPageCanRetainAndReturnToTheFirstPage() {
        val requests = ConcurrentLinkedQueue<Int>()
        val first = JSONObject().put("history", JSONArray().put(JSONObject().put("revision", 6).put("recorded_at", 1)
            .put("record", JSONObject().put("progress", "第一个可读页面")))).put("next_history_offset", 5)
        compose.setContent {
            Column {
                ReadingVersionPages("source-a", "source") { offset ->
                    requests.add(offset)
                    if (offset == 0) first else error("第二页持续失败")
                }
            }
        }
        compose.onNodeWithText("查看进度与随记的旧版本").performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("学习进度：第一个可读页面").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("更早版本").performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("读取失败 · 第二页持续失败").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("学习进度：第一个可读页面").assertExists()
        compose.onNodeWithText("返回已打开的版本页").performClick()
        compose.onNodeWithText("收起变化记录").performClick()
        compose.onNodeWithText("查看进度与随记的旧版本").performClick()
        compose.onNodeWithText("学习进度：第一个可读页面").assertExists()
        compose.runOnIdle { assertEquals(listOf(0, 5), requests.toList()) }
    }

    @Test fun reopeningHistoryAfterTwoSuccessfulAnnotationSavesShowsBothNewVersions() {
        val requests = ConcurrentLinkedQueue<Int>()
        val history = AtomicReference(listOf(annotationVersion(1, "initial")))
        val article = mutableStateOf(JSONObject().put("id", "archive-entry").put("url", "https://example.com/article")
            .put("body", "合成正文").put("user_note", "initial").put("_research_revision", 1))
        compose.setContent {
            val record = article.value
            ReadingBookDialog("归档文章", "合成来源", dismiss = {}) { size ->
                ReadingArticle(record, "合成助手", size, fetch = {}, source = {}, saveNote = { text ->
                    val revision = record.getLong("_research_revision") + 1
                    history.updateAndGet { listOf(annotationVersion(revision, text)) + it }
                    article.value = JSONObject(record.toString()).put("user_note", text).put("_research_revision", revision)
                }, skip = {})
                ReadingVersionPages(record.getString("id"), "entry", record.getLong("_research_revision")) { offset ->
                    requests.add(offset)
                    JSONObject().put("history", JSONArray(history.get().drop(offset))).put("next_history_offset", JSONObject.NULL)
                }
            }
        }
        compose.onNodeWithText("查看进度与随记的旧版本").performScrollTo().performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("你的批注：initial").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("收起变化记录").performScrollTo().performClick()
        compose.onNodeWithText("我的批注 · 已保存").performScrollTo().performClick()
        for (text in listOf("A", "B")) {
            compose.onNode(hasSetTextAction()).performTextReplacement(text)
            compose.onNodeWithText("保存批注").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(text, article.value.getString("user_note")) }
        }
        compose.onNodeWithText("查看进度与随记的旧版本").performScrollTo().performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("你的批注：B").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("你的批注：A").assertExists()
        compose.onNodeWithText("你的批注：initial").assertExists()
        compose.runOnIdle { assertEquals(listOf(0, 0), requests.toList()) }
    }

    @Test fun revisionChangeFromOlderPageRetriesFirstPageAndKeepsPreviousReadOnFailure() {
        val revision = mutableStateOf(6L)
        val badRead = AtomicBoolean(false)
        val versions = AtomicReference(listOf(annotationVersion(6, "上一批")))
        val requests = ConcurrentLinkedQueue<Int>()
        compose.setContent {
            Column {
                ReadingVersionPages("archive-entry", "entry", revision.value) { offset ->
                    requests.add(offset)
                    if (badRead.get()) error("新版第一页读取失败")
                    val rows = if (offset == 0) versions.get() else listOf(annotationVersion(1, "最早批注"))
                    JSONObject().put("history", JSONArray(rows))
                        .put("next_history_offset", if (offset == 0) 5 else JSONObject.NULL)
                }
            }
        }
        compose.onNodeWithText("查看进度与随记的旧版本").performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("你的批注：上一批").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("更早版本").performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("你的批注：最早批注").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            versions.set(listOf(annotationVersion(7, "最新批注")))
            badRead.set(true)
            revision.value = 7L
        }
        compose.waitUntil(3_000) { compose.onAllNodesWithText("读取失败 · 新版第一页读取失败").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("你的批注：最早批注").assertExists()
        compose.onNodeWithText("下方仍显示上次打开的版本页。").assertExists()
        compose.runOnIdle { badRead.set(false) }
        compose.onNodeWithText("重新读取旧版本").performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("你的批注：最新批注").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("你的批注：最早批注").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(0, 5, 0, 0), requests.toList()) }
    }

    private fun annotationVersion(revision: Long, note: String) =
        JSONObject().put("revision", revision).put("recorded_at", revision)
            .put("record", JSONObject().put("user_note", note))

    @Test fun closingNestedReaderFromBottomReturnsToTheTitleListPosition() {
        val items = (1..40).map { JSONObject().put("id", "book-$it").put("title", "合成书 $it") }
        val openBook = mutableStateOf<JSONObject?>(null)
        compose.setContent {
            BookshelfLayer("待读", items, "没有书", detailOpen = openBook.value != null) { openBook.value = it }
            openBook.value?.let { book ->
                ReadingBookDialog(book.getString("title"), "原始来源", dismiss = { openBook.value = null },
                    backLabel = "返回标题列表") {
                    repeat(80) { Text("本书段落 ${it + 1}") }
                }
            }
        }
        compose.onNodeWithText("查看标题").performClick()
        compose.onNodeWithContentDescription("待读 · 标题列表").performScrollToIndex(27)
        compose.onNodeWithText("合成书 28").assertIsDisplayed().performClick()
        compose.onNodeWithText("本书段落 80").performScrollTo()
        compose.onAllNodesWithText("返回标题列表").filter(hasClickAction())[0].assertIsDisplayed().performClick()
        compose.onNodeWithText("合成书 28").assertIsDisplayed()
    }
}
