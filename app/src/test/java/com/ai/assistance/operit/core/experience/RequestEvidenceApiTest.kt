package com.ai.assistance.operit.core.experience

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.InternalStateFrame
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Public receipt APIs keep their exact content and request/assistant boundaries. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RequestEvidenceApiTest {
    private lateinit var context: Context
    @Before fun setup() { context = RuntimeEnvironment.getApplication() }

    private fun events(key: String): List<JSONObject> {
        val rows = JSONObject(requireNotNull(RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS).get(key)))
            .getJSONArray("events")
        return (0 until rows.length()).map { rows.getJSONObject(it) }
    }

    @Test fun recallReadPreservesExactContentAndRoleAndRequestIsolation() {
        val evidence = RecallEvidence(context)
        evidence.save("chat", 100, "alpha", "第一条原文\nsecond line 🐾")
        evidence.save("chat", 100, "beta", "")
        evidence.save("chat", 100, null, "未指定角色的原文")
        evidence.save("other-chat", 100, "alpha", "其他会话")
        evidence.save("chat", 101, "alpha", "下一轮")

        val alpha = "方式：旧日回声标题召回\n第一条原文\nsecond line 🐾"
        val beta = "方式：旧日回声标题召回\n本次未注入旧日回声。"
        val unowned = "方式：旧日回声标题召回\n未指定角色的原文"
        assertEquals(alpha, RecallEvidence(context).read("chat", 100, "alpha"))
        assertEquals(beta, evidence.read("chat", 100, "beta"))
        assertEquals(setOf(alpha, beta, unowned), requireNotNull(evidence.read("chat", 100)).split("\n\n").toSet())
        assertEquals("方式：旧日回声标题召回\n下一轮", evidence.read("chat", 101, "alpha"))
        assertNull(evidence.read("chat", 100, "missing"))
        assertNull(evidence.read("chat", 999))
    }

    @Test fun selectedRecordsOnlyDeliveredSourcesAndBothDecisionListsForActiveRole() = runBlocking {
        val evidence = RecallEvidence(context)
        evidence.save("chat", 200, "alpha", "旧的检索节选")
        evidence.save("chat", 200, "beta", "另一角色的节选")
        val sources = linkedMapOf(
            "material:first" to JSONObject().put("id", "material:first").put("text", "逐字保留\n🦊").toString(),
            "material:second" to JSONObject().put("id", "material:second").put("text", "second source").toString(),
        )
        val materialDecision = JSONObject().put("id", "material:omitted").put("reason", "budget").toString()
        val attachmentDecision = JSONObject().put("id", "image:current").put("reason", "included").toString()
        val frame = InternalStateFrame("state-frame:actual", "alpha", "chat", 0, 1,
            setOf("input:actual"), emptyMap(), 1, materialSources = sources,
            materialDecisions = listOf(materialDecision), attachmentDecisions = listOf(attachmentDecision))

        evidence.selected(frame)
        val decisions = JSONArray(listOf(materialDecision, attachmentDecision).map { JSONObject(it) }).toString()
        val content = JSONArray(sources.values.map { JSONObject(it) }).toString() + "\n选择与省略：\n" + decisions
        assertEquals("方式：主体统一预算材料；工具正文仍见原返回\n$content", evidence.read("chat", 200, "alpha"))
        assertEquals("方式：旧日回声标题召回\n另一角色的节选", evidence.read("chat", 200, "beta"))
        val stored = JSONObject(requireNotNull(RequestEvidenceStore(context, RequestEvidenceStore.RECALL).get("chat:200:alpha")))
        assertEquals(frame.id, stored.getString("frame_id"))
        assertEquals(frame.roleId, stored.getString("role"))
        assertEquals("memory_selection", events("chat:200:alpha").single().getString("stage"))
        assertEquals(decisions, events("chat:200:alpha").single().getString("detail"))
        evidence.selected(frame.copy(roleId = "inactive"))
        assertNull(evidence.read("chat", 200, "inactive"))
    }

    @Test fun diagnosticsFanoutUsesOnlyCurrentSameChatReceiptsAndKeepsToolEvents() {
        val trace = RequestDiagnostics(context)
        trace.begin("chat", 299, "alpha")
        trace.append(trace.active("chat", "alpha"), "previous", "previous request")
        trace.begin("chat", 300, "alpha")
        trace.begin("chat", 300, "beta")
        trace.begin("chat", 300, null)
        trace.begin("other-chat", 300, "alpha")
        assertEquals("chat:300:alpha", trace.active("chat", "alpha"))
        assertEquals("chat:300:", trace.active("chat", null))
        assertNull(trace.active(null, "alpha"))
        assertNull(trace.active("chat", "missing"))

        trace.tool(trace.active("chat", "alpha"), ToolResult("query_memory", true, StringResultData("actual memory result")))
        trace.tool(trace.active("chat", "alpha"), ToolResult("sleep", false, StringResultData("unused"), "denied"))
        RequestDiagnostics.append(context, "chat", "background", "same chat receipt")
        trace.append(null, "ignored", "not recorded")

        val alpha = events("chat:300:alpha")
        assertEquals(listOf("工具执行", "实际记忆返回", "工具执行", "background"), alpha.map { it.getString("stage") })
        assertEquals(listOf("query_memory：成功\n", "actual memory result", "sleep：失败\ndenied", "same chat receipt"),
            alpha.map { it.getString("detail") })
        assertEquals("same chat receipt", events("chat:300:beta").single().getString("detail"))
        assertEquals("same chat receipt", events("chat:300:").single().getString("detail"))
        assertEquals("previous request", events("chat:299:alpha").single().getString("detail"))
        assertTrue(events("other-chat:300:alpha").isEmpty())
        assertFalse(requireNotNull(trace.read("chat", 300, "beta")).contains("actual memory result"))
        assertTrue(requireNotNull(trace.read("chat", 300)).contains("actual memory result"))
        assertNull(trace.read("chat", 300, "missing"))
    }

    @Test fun concurrentAppendsFromSeparateWrappersKeepEveryEventOnce() = runBlocking {
        RequestDiagnostics(context).begin("concurrent", 400, "alpha")
        val key = requireNotNull(RequestDiagnostics(context).active("concurrent", "alpha"))
        (0 until 6).map { worker -> async(Dispatchers.IO) {
            val trace = RequestDiagnostics(context)
            repeat(5) { index -> trace.append(key, "parallel", "$worker:$index") }
        } }.awaitAll()
        val recorded = events(key)
        assertEquals(30, recorded.size)
        assertEquals((0 until 6).flatMap { worker -> (0 until 5).map { "$worker:$it" } }.toSet(),
            recorded.map { it.getString("detail") }.toSet())
        assertTrue(recorded.all { it.getString("stage") == "parallel" && it.getLong("time") > 0 })
    }
}
