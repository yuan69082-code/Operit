package com.ai.assistance.operit.data.repository

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.model.ImportStrategy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryHistoryIntegrationTest {
    private fun repository(id: String = UUID.randomUUID().toString()) =
        MemoryRepository(RuntimeEnvironment.getApplication(), id)

    @Test fun oldDetailRemainsSearchableAfterCompressionAndUnrelatedMemoriesDoNotFillSlots(): Unit = runBlocking {
        val repo = repository()
        val memory = Memory(title = "早餐经历", content = "日常记录".repeat(500) + "那次绕路买肠粉加了鸡蛋，四点吃的")
        repo.saveMemory(memory)
        repo.updateMemory(memory, memory.title, "最近更喜欢在食堂吃")
        repeat(10) { repo.saveMemory(Memory(title = "更新的记录$it", content = "今天看电影")) }
        val rows = repo.subjectMaterials(listOf("肠粉", "鸡蛋"), 0, includeIndependent = false)
        assertEquals(listOf(memory.id), rows.map { it.id })
        val excerpt = MemoryHistory.recall(rows.single(), listOf("肠粉", "鸡蛋"))
        assertTrue(excerpt, excerpt.contains("四点吃的"))
        assertTrue(excerpt, excerpt.contains("非当前事实"))
        assertTrue(excerpt, excerpt.contains("最近更喜欢在食堂吃"))
        assertTrue(excerpt.length <= 700)
        assertTrue(repo.subjectMaterials(listOf("完全无关的话题"), 0, includeIndependent = false).isEmpty())
        assertEquals(listOf(memory.id), repo.searchMemories("肠粉", semanticWeight = 0f, automaticRecall = true).map { it.id })
    }

    @Test fun updateMergeReloadAndExportKeepThenAndNowSeparate(): Unit = runBlocking {
        val profile = UUID.randomUUID().toString()
        val repo = repository(profile)
        val source = MemoryHistory.SourceWindow("original-window", 1000, 2000)
        val food = Memory(title = "肠粉", content = "四点绕路买肠粉，加了鸡蛋")
        repo.saveMemory(food, source)
        // This is the in-place mutation used by the existing extraction and document APIs.
        food.content = "最近吃腻了肠粉"
        repo.saveMemory(food, source)
        repo.saveMemory(food, source)
        assertEquals(2, MemoryHistory.version(repo.findMemoryById(food.id)!!))
        val other = Memory(title = "早餐", content = "通常在食堂吃")
        repo.saveMemory(other)
        val merged = requireNotNull(repo.mergeMemories(listOf(food.title, other.title),
            "早餐变化", "以前绕路买肠粉，最近吃腻了，通常吃食堂", emptyList(), ""))
        val reloaded = repository(profile)
        assertNull(reloaded.findMemoryByUuid(food.uuid)) // writes/deletes never redirect
        val redirected = requireNotNull(reloaded.resolveMemoryUuidForRead(food.uuid))
        assertEquals(merged.uuid, redirected.uuid)
        val page = MemoryHistory.page(redirected, 0, 10)
        assertEquals(3, page.getInt("total"))
        assertTrue(page.toString().contains("四点绕路买肠粉，加了鸡蛋"))
        assertTrue(page.toString().contains("最近吃腻了肠粉"))
        assertTrue(page.toString().contains("original-window"))
        assertEquals(1, MemoryHistory.sources(redirected).length())
        assertNull(repository().resolveMemoryUuidForRead(food.uuid))

        val imported = repository()
        imported.importMemoriesFromJson(reloaded.exportMemoriesToJson(), ImportStrategy.UPDATE)
        val restored = requireNotNull(imported.resolveMemoryUuidForRead(food.uuid))
        assertEquals(page.getJSONArray("items").toString(), MemoryHistory.page(restored, 0, 10).getJSONArray("items").toString())
        assertEquals(merged.content, restored.content)
    }

    @Test fun oldRecordsAreVersionedFromFirstEditAndHistoryPagesDoNotRepeat(): Unit = runBlocking {
        val repo = repository()
        val memory = Memory(title = "一个人的偏好", content = "喜欢")
        repo.saveMemory(memory)
        listOf("吃腻了", "又想吃了", "只是偶尔想吃", "现在喜欢别的").forEach {
            repo.updateMemory(memory, memory.title, it)
        }
        val latest = requireNotNull(repo.findMemoryById(memory.id))
        assertEquals(5, MemoryHistory.version(latest))
        val first = MemoryHistory.page(latest, 0)
        val last = MemoryHistory.page(latest, first.getInt("next_offset"))
        assertEquals(3, first.getJSONArray("items").length())
        assertEquals(1, last.getJSONArray("items").length())
        assertTrue(last.isNull("next_offset"))
        assertEquals("喜欢", last.getJSONArray("items").getJSONObject(0).getString("content"))
        assertEquals(0, MemoryHistory.sources(latest).length()) // never manufacture old provenance
    }

    @Test fun longOldTextIsPagedWithoutLosingItsEndAndDeleteRemovesItsOwnedArchive(): Unit = runBlocking {
        val profile = UUID.randomUUID().toString()
        val repo = repository(profile)
        val raw = "原话".repeat(5000) + "最后的具体时间是四点"
        val memory = Memory(title = "长原话", content = raw)
        repo.saveMemory(memory)
        repo.updateMemory(memory, memory.title, "简短的现在理解")
        val latest = repo.findMemoryById(memory.id)!!
        assertTrue(MemoryHistory.page(latest, 0).getJSONArray("items").getJSONObject(0).getBoolean("excerpt"))
        var offset = 0
        val complete = StringBuilder()
        do {
            val page = MemoryHistory.read(latest, memory.uuid, 1, offset)
            complete.append(page.getString("text"))
            offset = if (page.isNull("next_offset")) -1 else page.getInt("next_offset")
        } while (offset >= 0)
        assertEquals(raw, org.json.JSONObject(complete.toString()).getString("content"))
        assertTrue(repo.deleteMemory(memory.id))
        assertNull(repo.resolveMemoryUuidForRead(memory.uuid))
        val properties = com.ai.assistance.operit.data.db.ObjectBoxManager.get(RuntimeEnvironment.getApplication(), profile)
            .boxFor(com.ai.assistance.operit.data.model.MemoryProperty::class.java)
        assertEquals(0, properties.all.count { it.key.startsWith("continuity:") })
    }
}
