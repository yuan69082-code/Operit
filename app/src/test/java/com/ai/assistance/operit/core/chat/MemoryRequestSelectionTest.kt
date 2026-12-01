package com.ai.assistance.operit.core.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryRequestSelectionTest {
    private fun block(id: String, text: String) = "[[operit-memory:$id:2]][[operit-memory-text]]$text[[/operit-memory-text]][[/operit-memory]]"
    private fun bundle(text: String) = "<attachment id=\"message_insert_extra_bundle_1\" type=\"text/plain\">时间：下午\n$text</attachment>"
    private fun source(text: String) = JSONObject().put("type", "memory_record").put("text", text)
        .put("locator", JSONObject().put("uuid", "one").put("revision", 2)).toString()

    @Test fun duplicateExcerptsAreRemovedOnlyInsideKnownBundleAndDifferentOldDetailSurvives() {
        val same = block("one", "肠粉 &amp; 鸡蛋")
        val distinct = block("one", "旧记录绕路")
        val text = "用户原话：$same\n" + bundle(same + distinct)
        val result = MemoryRequestSelection.filter(text, listOf(source("肠粉 & 鸡蛋")))
        assertTrue(result.startsWith("用户原话：$same"))
        assertFalse(result.substringAfter("<attachment").contains(same))
        assertTrue(result.contains(distinct))
        assertTrue(result.contains("时间：下午"))
        assertEquals(text, MemoryRequestSelection.filter(text.replace("extra_bundle_", "other_"), emptyList())
            .replace("other_", "extra_bundle_"))
    }
    @Test fun sharedAllowanceBoundsTwoPathsWithoutCuttingAnEntry() {
        val text = bundle((0..9).joinToString { block("m$it", "甲".repeat(650)) })
        val selected = source("已有记忆".repeat(500))
        val result = MemoryRequestSelection.filter(text, listOf(selected))
        assertTrue(result.length + selected.length < 4200)
        assertEquals(Regex("\\[\\[operit-memory:m").findAll(result).count(), Regex("\\[\\[/operit-memory]]").findAll(result).count())
    }
    @Test fun attachmentReceiptsExplainDuplicateAndBudgetDecisions() {
        val selection = MemoryRequestSelection.select(bundle(block("one", "肠粉与鸡蛋") + block("long", "甲".repeat(5000))), listOf(source("肠粉与鸡蛋")))
        val trace = selection.decisions.map { JSONObject(it) }
        assertEquals(listOf("duplicate_of_host_or_attachment", "ordinary_memory_budget"), trace.map { it.getString("reason") })
        assertTrue(trace.none { it.getBoolean("selected") })
        assertFalse(selection.text.contains("ordinary_memory_budget"))
    }
}
