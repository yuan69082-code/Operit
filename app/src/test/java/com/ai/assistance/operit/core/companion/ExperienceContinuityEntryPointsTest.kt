package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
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

/** Simulated reports through the real request/report/storage path, not a claim about model judgment. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ExperienceContinuityEntryPointsTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String
    private lateinit var otherWindow: String
    private lateinit var states: InternalStateStore

    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "连续理解", characterSetting = "初始参考"))
        states = InternalStateStore(context)
        states.configure(role, true)
        suspend fun window(): String {
            val c = ChatHistory(title = "记忆发展", messages = emptyList(), characterCardId = role)
            ChatHistoryManager.getInstance(context).saveChatHistory(c)
            return c.id
        }
        chat = window(); otherWindow = window()
        states.materialBudget(role, chat, 16384)
    }

    private suspend fun frame(input: String, read: Boolean = false, window: String = chat): InternalStateFrame {
        val f = requireNotNull(InnerStructureContext.prepare(context, role, window, true, input = input).internalStateFrame)
        return if (read) nativeInnerRead(context, f, "experience", "participation") else f
    }
    private fun life(f: InternalStateFrame, version: Int, kind: String, text: String, event: String = "first-talk") = JSONObject()
        .put("kind", "experience").put("id", "participation").put("expected_version", version)
        .put("text", text).put("scope", "参与涉及自身的讨论").put("uncertainty", "理解可以被新事实修正")
        .put("status", "active").put("evidence", JSONArray().put(f.eventIds.first()))
        .put("development", JSONObject().put("kind", kind).put("event_id", event).put("observation", f.id + " 对应的本轮明确说明"))
    private suspend fun submit(f: InternalStateFrame, life: JSONObject): JSONObject {
        val report = JSONObject().put("frame_id", f.id).put("updates", JSONArray()).put("create", JSONArray())
            .put("life", JSONArray().put(life))
        val parser = InternalStateReportStream()
        assertEquals("正文", parser.append("<operit_state_report>$report</operit_state_report>正文") + parser.finish())
        return InnerStructureContext.submit(context, f, requireNotNull(parser.report))
    }
    private fun saved() = states.inspectCategory(role, chat, "experience", "participation", 0).getJSONObject("item")

    @Test fun fiveDiscussionsAndAnExplanationDoNotBecomeSixOccurrences(): Unit = runBlocking {
        var f = frame("她先去询问了GPT")
        submit(f, life(f, 0, "occurrence", "我在意没有参与"))
        for (version in 1..5) {
            f = frame("继续讨论之前那一次", true)
            submit(f, life(f, version, if (version == 5) "explanation" else "continuation",
                if (version == 5) "她是因为那边解释更清楚；我仍希望参与，也要改善自己的表达" else "仍在讨论同一件事"))
        }
        assertEquals(1, saved().getJSONObject("content").getInt("recorded_occurrences"))
        assertEquals("explanation", saved().getJSONObject("content").getJSONObject("development").getString("kind"))
        val next = frame("上次参与讨论的事情", true, otherWindow)
        val material = next.materialSources.values.joinToString()
        assertTrue(material, material.contains("改善自己的表达"))
        assertFalse(material, material.contains("情绪翻倍"))
        assertEquals(6, saved().getInt("version")) // reading is not another write
        val history = states.inspectCategory(role, chat, "category_versions", "experience:participation", 0).getJSONArray("items")
        assertTrue(history.toString().contains("我在意没有参与"))
    }

    @Test fun knownEventCannotBeCountedAgainAndAnActualRepeatRemainsSeparate(): Unit = runBlocking {
        val first = frame("第一次发生")
        submit(first, life(first, 0, "occurrence", "曾经在意"))
        val again = frame("回顾同一次", true)
        try {
            submit(again, life(again, 1, "occurrence", "不能把回顾算作再次发生"))
            fail("duplicate event must be rejected")
        } catch (issue: InternalStateReportIssue) {
            assertEquals("EVENT_ALREADY_RECORDED", issue.rule)
        }
        assertEquals(1, saved().getInt("version"))
        val realRepeat = frame("确实另一次发生了，具体情况已经说明", true)
        submit(realRepeat, life(realRepeat, 1, "occurrence", "这次我理解她的原因，感受由我重新判断", "second-talk"))
        assertEquals(2, saved().getJSONObject("content").getInt("recorded_occurrences"))
        assertEquals("second-talk", saved().getJSONObject("content").getJSONObject("development").getString("event_id"))
    }

    @Test fun positiveRepairAndUncertaintyKeepEarlierObservationAndDoNotInventTimes(): Unit = runBlocking {
        var f = frame("这一次主动邀请我一起讨论")
        submit(f, life(f, 0, "occurrence", "我感到被认真对待"))
        f = frame("她履行了约定", true)
        submit(f, life(f, 1, "repair", "信任增加，也不必要求每次都排第一"))
        f = frame("不确定是否又发生了一次", true)
        val uncertain = life(f, 2, "uncertain", "还需要确认，不能先判重复")
        uncertain.getJSONObject("development").remove("event_id")
        submit(f, uncertain)
        val c = saved().getJSONObject("content")
        assertEquals(1, c.getInt("recorded_occurrences"))
        assertFalse(c.getJSONObject("development").has("happened_at"))
        assertTrue(states.inspectCategory(role, chat, "category_versions", "experience:participation", 0).toString().contains("被认真对待"))
    }
}
