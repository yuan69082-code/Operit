package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyParameterReplayTest {
    @get:org.junit.Rule val appLog = com.ai.assistance.operit.util.JvmAppLogRule()

    @Test fun proxyObjectSurvivesXmlAndStillAnswersTheConcreteTool() {
        for ((name, target) in listOf("package_proxy" to "demo:inspect", "proxy" to "read_file")) {
            val original = JSONObject()
                .put("n", 0).put("flag", false)
                .put("nested", JSONObject().put("items", JSONArray().put(1).put(2).put("0").put(JSONObject.NULL)))
                .put("literal", """{"key":"value"}""").put("escaped", "  <a> & &quot;  ")
            val input = JSONObject().put("tool_name", target).put("params", original)
            val function = JSONObject().put("name", name).put("arguments", input.toString())
            val xml = StructuredToolCallBridge.convertToolCallPayloadToXml(
                JSONArray().put(JSONObject().put("type", "function").put("function", function)).toString())
            val turns = listOf(
                PromptTurn(PromptTurnKind.USER, "合成请求"),
                PromptTurn(PromptTurnKind.ASSISTANT, xml),
                PromptTurn(PromptTurnKind.TOOL_RESULT,
                    """<tool_result name="$target"><content>answer</content></tool_result>""", target)
            )
            val messages = JSONArray(StructuredToolCallBridge.buildMessagesJson(turns, false))
            val call = messages.getJSONObject(1).getJSONArray("tool_calls").getJSONObject(0)
            val replay = call.getJSONObject("function")
            assertEquals(name, replay.getString("name"))
            val arguments = JSONObject(replay.getString("arguments"))
            assertEquals(target, arguments.getString("tool_name"))
            val params = arguments.getJSONObject("params")
            assertEquals(0, params.get("n"))
            assertEquals(false, params.get("flag"))
            val items = params.getJSONObject("nested").getJSONArray("items")
            assertEquals(1, items.get(0))
            assertEquals(2, items.get(1))
            assertEquals("0", items.get(2))
            assertTrue(items.isNull(3))
            assertEquals(original.getString("literal"), params.get("literal"))
            assertEquals(original.getString("escaped"), params.get("escaped"))
            assertEquals(call.getString("id"), messages.getJSONObject(2).getString("tool_call_id"))
            assertEquals("answer", messages.getJSONObject(2).getString("content"))
        }
    }

    @Test fun objectLookingTextOnlyDecodesForTheProxyParamsField() {
        val text = """{"n":0}"""
        for (name in listOf("write_file", "demo:inspect", "use_package", "other_proxy")) {
            assertEquals(text, StructuredToolCallBridge.replayParameter(name, "params", text))
        }
        for (name in listOf("proxy", "package_proxy")) {
            assertEquals(text, StructuredToolCallBridge.replayParameter(name, "tool_name", text))
            assertTrue(StructuredToolCallBridge.replayParameter(name, "params", "{}") is JSONObject)
            for (raw in listOf("", "false", "null", "[1,2]", "0", "{", "{]", "{}{}", """{"n":}""")) {
                assertEquals(raw, StructuredToolCallBridge.replayParameter(name, "params", raw))
            }
        }
    }
}
