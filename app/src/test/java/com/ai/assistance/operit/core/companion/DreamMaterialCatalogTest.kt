package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.memory.DailyMemoryIndex
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.data.db.ObjectBoxManager
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Date
import kotlin.random.Random

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DreamMaterialCatalogTest {
    private lateinit var context: Context
    private lateinit var role: String
    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "取材测试", characterSetting = "参考"))
        InternalStateStore(context).configure(role, true)
    }
    @Test fun oldChatAndSummariesArePagedWithAssistantAndHiddenMessageIsolation(): Unit = runBlocking {
        val history = ChatHistoryManager.getInstance(context)
        val text = "旧日线索" + "🌙".repeat(1400)
        val chat = ChatHistory(title = "很多年前", characterCardId = role, messages = listOf(
            ChatMessage("user", text, timestamp = 1L), ChatMessage("summary", "旧摘要线索", timestamp = 2L),
            ChatMessage("user", "后台唤醒内容", timestamp = 3L, displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER)))
        history.saveChatHistory(chat)
        history.saveChatHistory(ChatHistory(title = "他人", characterCardId = "foreign-role", messages = listOf(ChatMessage("user", "他人秘密线索", timestamp = 4L))))
        val catalog = DreamMaterialCatalog(context, role)
        val page = catalog.page("chat", "线索", until = 10)
        assertEquals(1L, page.getLong("total"))
        val id = page.getJSONArray("items").getJSONObject(0).getString("id")
        val selected = catalog.fragment("chat", id, 600)
        assertEquals(600, selected.getString("text").codePointCount(0, selected.getString("text").length))
        assertEquals(1200, selected.getInt("next_start"))
        assertFalse(Character.isLowSurrogate(selected.getString("text").first()))
        assertEquals(1L, catalog.page("summary").getLong("total"))
        assertEquals(0L, catalog.page("chat", from = 100).getLong("total"))
        withContext(AssistantScope.executionContext("foreign-role")) {
            assertThrows(IllegalArgumentException::class.java) { DreamMaterialCatalog(context, role) }
        }
    }
    @Test fun onlyAcknowledgedMemoryOfTheDreamingAssistantIsBrowsable(): Unit = runBlocking {
        val card = CharacterCardManager.getInstance(context).getCharacterCard(role)
        ObjectBoxManager.get(context, requireNotNull(card.memoryProfileId)).boxFor(Memory::class.java).put(
            Memory(title = "旧库独有", content = "旧库正文", importance = 0f, updatedAt = Date(1), createdAt = Date(1)))
        val catalog = DreamMaterialCatalog(context, role)
        assertEquals(0L, catalog.page("memory").getLong("total"))
        putMemory("other", "他人正文", actor = "another-assistant")
        putMemory("pending", "未确认正文", acknowledged = false)
        assertTrue(catalog.sample(setOf("memory")).isEmpty())
        for (id in listOf("other", "pending")) {
            try { catalog.fragment("memory", id); fail("outside visible memory") }
            catch (_: IllegalArgumentException) { }
        }
        putMemory("old", "🌙".repeat(601) + "Milk%_")
        putMemory("new", "新线索", at = 2)
        val page = catalog.page("memory", limit = 1)
        assertEquals(2L, page.getLong("total"))
        assertEquals("new", page.getJSONArray("items").getJSONObject(0).getString("id"))
        val next = catalog.page("memory", offset = page.getInt("next_offset"), limit = 1)
        assertEquals("old", next.getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals(1L, catalog.page("memory", "milk%_", from = 1, until = 2).getLong("total"))
        assertEquals(0L, catalog.page("memory", "milk%_", from = 2).getLong("total"))
        assertEquals("🌙Milk%_", catalog.fragment("memory", "old", 600).getString("text"))
    }

    private fun putMemory(id: String, text: String, at: Long = 1, actor: String = role, acknowledged: Boolean = true) {
        DailyMemoryIndex(context).put(actor, id, 1, id, text, emptyList(), "event", at, 100, "", null, JSONArray())
        if (acknowledged) DailyMemoryStore(context).registerRecord(actor, id, 1, JSONObject()
            .put("title", id).put("kind", "event").put("layer", 3).put("importance", 0.0)
            .put("state", "active").put("protected", false).put("retention", "cold"), at, "receipt-$id", 100)
    }

    @Test fun everySourceFamilyIncludingOldLowWeightAndArchivedTodosCanBeDrawn(): Unit = runBlocking {
        val store = CompanionStore(context)
        putMemory("old", "很久以前的一次散步")
        store.update("role:$role") { it.put("library", JSONArray().put(JSONObject().put("id", "old-library")
            .put("title", "旧资料").put("content", "古老地图上有一座桥").put("updated", 2L))) }
        AssistantRoom(context, role).saveDiary(null, "2001-01-01", "旧日记", "记得那一次海边散步", "", false, null)
        store.withResearch(role) { archive ->
            archive.researchWrite("task", JSONObject().put("id", "archived-task").put("title", "久远待办")
                .put("detail", "去看那座旧桥").put("status", "archived").put("updated", 3L))
            archive.researchWrite("entry", JSONObject().put("id", "old-reading").put("title", "旧书")
                .put("body", "书里写着桥的来历").put("note", "我的旧随记").put("state", "saved").put("updated", 4L))
        }
        val catalog = DreamMaterialCatalog(context, role)
        val kinds = setOf("memory", "library", "diary", "todo", "reading")
        val samples = catalog.sample(kinds, Random(9))
        assertEquals(kinds, samples.map { it.getString("kind") }.toSet())
        assertEquals("archived-task", samples.single { it.getString("kind") == "todo" }.getString("record_id"))
        assertEquals(1L, catalog.page("reading", "旧随记", until = 10).getLong("total"))
        assertEquals(1L, catalog.page("memory", until = 10).getLong("total"))
        val selection = catalog.fragment("library", "old-library")
        DreamNightPreset(context).save(role, null, "", "日常", "normal", "short", selected = listOf(selection), sourceKinds = emptySet())
        store.update("role:$role") { it.getJSONArray("library").getJSONObject(0).put("content", "后来改写了") }
        assertEquals("古老地图上有一座桥", DreamNightPreset(context).claim(role, "one-dream", System.currentTimeMillis())!!
            .getJSONArray("selected").getJSONObject(0).getString("text"))
        assertEquals("archived", store.withResearch(role) { it.researchRow("task", "archived-task")!!.getString("status") })
    }
}
