package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.llmprovider.OpenAIResponsesProvider
import com.ai.assistance.operit.api.chat.llmprovider.SingleApiKeyProvider
import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind.*
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DailyMemoryPrefixTest {
    @Test fun shortTurnAndTitleLookupShareHistoryButKeepTheirOwnLiveMaterial(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val role = CharacterCardManager.getInstance(context)
            .createCharacterCard(CharacterCard("", "合成主体", characterSetting = "园艺"))
        val chat = ChatHistory(title = "合成记录", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(chat)
        InternalStateStore(context).configure(role, true)
        InternalStateStore(context).materialBudget(role, chat.id, 16384)
        DailyMemoryStore(context).activate(role, "Asia/Shanghai", 1_800_000_000_000L)
        val library = CompanionStore(context)
        library.saveEntry(library.scope(chat.id, role), null, "海棠花园的风铃", "园艺",
            "knowledge", "未读取的合成正文", null, listOf("风铃"))
        EchoThemes.saveTheme(context, role, "风铃", listOf("蓝色风铃"))

        // Capture the RequestBody after conversion and key selection. No network dispatch.
        val requests = mutableListOf<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = requireNotNull(chain.request().body)
            val buffer = Buffer()
            body.writeTo(buffer)
            assertEquals(body.contentLength(), buffer.size)
            requests.add(JSONObject(buffer.readUtf8()))
            val answer = """{"output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(answer.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val provider = OpenAIResponsesProvider("https://example.test/v1/responses",
            SingleApiKeyProvider("synthetic"), "synthetic", client, enableToolCall = true)
        val prefix = listOf(PromptTurn(SYSTEM, "园艺记录"), PromptTurn(USER, "第一轮"),
            PromptTurn(ASSISTANT, "已记录"))
        for (input in listOf("嗯", "蓝色风铃")) {
            val contextSections = CompanionContext.compose(context, chat.id, role, JSONObject(), false, input)
            val turns = prefix + PromptTurn(USER, input)
            val projected = CurrentRequestContext.finalizeBoundRequest(
                CurrentRequestContext.stage(turns, contextSections), input, contextSections.internalStateFrame)
            assertEquals(turns, CurrentRequestContext.clearPrevious(projected))
            provider.sendMessage(context, projected, stream = false, enableRetry = false,
                availableTools = listOf(ToolPrompt("companion_library", "按编号读取原文")))
                .collect { }
        }
        assertEquals(2, requests.size)
        val (first, second) = requests
        assertEquals(first.getString("prompt_cache_key"), second.getString("prompt_cache_key"))
        assertEquals(first.getJSONArray("tools").toString(), second.getJSONArray("tools").toString())
        val a = first.getJSONArray("input")
        val b = second.getJSONArray("input")
        assertEquals(5, a.length())
        assertEquals(a.length(), b.length())
        for (i in 0 until a.length() - 1) assertEquals(a.get(i).toString(), b.get(i).toString())
        assertTrue(a.getJSONObject(1).getString("content").contains("title_index_only"))
        val short = a.getJSONObject(4).getString("content")
        val lookup = b.getJSONObject(4).getString("content")
        assertTrue(short.endsWith("嗯"))
        assertFalse(short.contains("海棠花园的风铃"))
        assertTrue(lookup.endsWith("蓝色风铃"))
        assertTrue(lookup.contains("海棠花园的风铃"))
        assertFalse(lookup.contains("未读取的合成正文"))
    }
}
