package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.api.chat.enhance.InputProcessor
import com.ai.assistance.operit.core.chat.hooks.*
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.defaultTool.standard.MemoryQueryToolExecutor
import com.ai.assistance.operit.core.tools.javascript.JsNativeInterfaceDelegates
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PromptMemoryIdentityTest {
    @Before fun openDatabase() {
        // Other native-storage fixtures close Room. Its cached DAOs must not be
        // reused by createCharacterCard's legacy-owner migration in this fixture.
        AppDatabase.closeDatabase()
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
    }

    @Test fun automaticRecallKeepsHostOwnerAcrossAsyncBridgeAndIgnoresSpoofedCaller(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Application
        val cards = CharacterCardManager.getInstance(context)
        val a = cards.createCharacterCard(CharacterCard("", "窗口甲"))
        val b = cards.createCharacterCard(CharacterCard("", "窗口乙"))
        val store = DailyMemoryStore(context)
        val index = DailyMemoryIndex(context)
        for (actor in listOf(a, b)) {
            store.activate(actor, "Asia/Shanghai", System.currentTimeMillis())
            index.put(actor, "memory-$actor", 1, "牛奶", "只属于$actor", emptyList(), "event", 10, 20, "", null, JSONArray())
            store.registerRecord(actor, "memory-$actor", 1, JSONObject().put("title", "牛奶").put("kind", "event")
                .put("layer", 1).put("importance", 0.5).put("protected", false).put("state", "active"), 10, "op-$actor", 20)
        }
        com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences(context)
        val handler = AIToolHandler.getInstance(context)
        handler.registerTool("query_memory", executor = MemoryQueryToolExecutor(context))
        val pending = mutableListOf<Pair<String, CompletableFuture<JSONObject>>>()
        val hook = object : PromptInputHook {
            override val id = "test.host-memory-identity"
            override fun onEvent(context: PromptHookContext): PromptHookMutation? {
                if (context.stage != "before_process") return null
                val actor = requireNotNull(AssistantScope.callerId())
                val result = CompletableFuture<JSONObject>()
                pending.add(actor to result)
                JsNativeInterfaceDelegates.callToolAsync(handler, actor, "default", "query_memory",
                    JSONObject().put("query", "牛奶").put("caller_card_id", if (actor == a) b else a).toString(),
                    ConcurrentHashMap(), "binary:", 100_000,
                    sendToolResult = { _, raw, _ -> result.complete(JSONObject(raw)) },
                    executionContext = AssistantScope.executionContext(actor))
                return null
            }
        }
        PromptHookRegistry.registerPromptInputHook(hook)
        try {
            InputProcessor.processUserInput(context, "牛奶", roleCardId = a)
            InputProcessor.processUserInput(context, "牛奶", roleCardId = b)
            assertNull(AssistantScope.callerId())
            assertEquals(2, pending.size)
            for ((actor, future) in pending) {
                val result = future.get(15, TimeUnit.SECONDS)
                assertTrue(result.toString(), result.getBoolean("success"))
                val rows = result.getJSONObject("data").getJSONArray("memories")
                assertEquals(1, rows.length())
                assertEquals("memory-$actor", rows.getJSONObject(0).getString("uuid"))
            }
        } finally { PromptHookRegistry.unregisterPromptInputHook(hook.id) }
    }
}
