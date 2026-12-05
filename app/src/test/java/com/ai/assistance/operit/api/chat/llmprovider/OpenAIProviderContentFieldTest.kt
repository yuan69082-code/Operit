package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ImagePoolManager
import com.ai.assistance.operit.util.OperitPaths
import java.io.File
import java.nio.file.Files
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock

class OpenAIProviderContentFieldTest {

    @Test
    fun `chat completions content field removes responses protocol markup`() {
        val provider = openAiProvider()
        val context = mock<Context>()
        val content =
            "<meta provider=\"openai:responses_reasoning\">reasoning</meta>" +
                "<meta provider=\"openai:responses_output_item\">web-search</meta>" +
                "<search provider=\"deepseek\"><query>q</query></search>" +
                "answer"

        assertEquals("answer", provider.buildContentField(context, content, role = "assistant"))
    }

    @Test
    fun `responses content field preserves protocol markup for adapter conversion`() {
        val provider = responsesProvider()
        val context = mock<Context>()
        val content =
            "<meta provider=\"openai:responses_output_item\">web-search</meta>" +
                "<search provider=\"deepseek\"><query>q</query></search>" +
                "answer"

        assertEquals(content, provider.buildContentField(context, content, role = "assistant"))
    }

    @Test
    fun `live image stays separate while serialized historical link preserves host frame`() {
        val poolRoot = Files.createTempDirectory("openai-host-frame-test").toFile()
        val systemLog = AppLogger.enableSystemLog
        val fileLog = AppLogger.enableFileLogging
        AppLogger.enableSystemLog = false
        AppLogger.enableFileLogging = false
        try {
            ImagePoolManager.initialize(poolRoot, preloadNow = false)
            val pool = OperitPaths.imagePoolDir(poolRoot)
            File(pool, "current-image.dat").writeText("aW1hZ2U=")
            File(pool, "current-image.meta").writeText("""{"mimeType":"image/png","width":1,"height":1}""")

            // Android state JSON escapes the historical closing slash. It must not
            // consume the current image's closing tag or hide the later frame_id.
            val state = """{"important_changes":[{"detail":"<link type=\"image\" id=\"historical-image\">old<\/link>"}],"frame_id":"state-frame:current"}"""
            val host = "<operit_request_context source=\"host\" scope=\"current_turn\">\n" +
                "<operit_state>\n$state\n</operit_state>\n</operit_request_context>"
            val content = "$host\n\nquestion <link type=\"image\" id=\"current-image\">new</link> end"
            val parts = openAiProvider(supportsVision = true)
                .buildContentField(mock<Context>(), content, role = "user") as JSONArray

            assertEquals(2, parts.length())
            assertEquals("image_url", parts.getJSONObject(0).getString("type"))
            assertEquals("data:image/png;base64,aW1hZ2U=",
                parts.getJSONObject(0).getJSONObject("image_url").getString("url"))
            assertEquals("text", parts.getJSONObject(1).getString("type"))
            assertEquals("$host\n\nquestion  end", parts.getJSONObject(1).getString("text"))
        } finally {
            ImagePoolManager.clear()
            poolRoot.deleteRecursively()
            AppLogger.enableSystemLog = systemLog
            AppLogger.enableFileLogging = fileLog
        }
    }

    private fun openAiProvider(supportsVision: Boolean = false): OpenAIProvider =
        OpenAIProvider(
            apiEndpoint = "https://example.test/v1/chat/completions",
            apiKeyProvider = SingleApiKeyProvider("test-key"),
            modelName = "test-model",
            client = OkHttpClient(),
            supportsVision = supportsVision,
        )

    private fun responsesProvider(): OpenAIProvider =
        object : OpenAIProvider(
            apiEndpoint = "https://example.test/v1/responses",
            apiKeyProvider = SingleApiKeyProvider("test-key"),
            modelName = "test-model",
            client = OkHttpClient(),
        ) {
            override val useResponsesApi: Boolean = true
        }
}
