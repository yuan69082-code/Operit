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
        return submitFields(f, JSONObject().put("life", JSONArray().put(life)))
    }
    private suspend fun submitFields(f: InternalStateFrame, fields: JSONObject): JSONObject {
        val report = JSONObject().put("frame_id", f.id).put("updates", JSONArray()).put("create", JSONArray())
        fields.keys().forEach { report.put(it, fields.get(it)) }
        val parser = InternalStateReportStream()
        assertEquals("正文", parser.append("<operit_state_report>$report</operit_state_report>正文") + parser.finish())
        return InnerStructureContext.submit(context, f, requireNotNull(parser.report))
    }
    private fun saved() = states.inspectCategory(role, chat, "experience", "participation", 0).getJSONObject("item")

    @Test fun newUnderstandingEmotionsAndDirectionInfluenceEachOtherAndPersistWithoutReplay(): Unit = runBlocking {
        com.ai.assistance.operit.core.experience.RequestDiagnostics(context).begin(chat, 100, role)
        val instructions = InnerStructureContext.prepare(context, role, chat, true, input = "开始讨论").instructions
        assertTrue(instructions.contains("development"))
        val contract = SubjectContracts.query("life").getString("contract")
        assertTrue(contract.contains("recorded_occurrences"))
        assertTrue(contract.contains("category_versions"))
        assertTrue(contract.contains("unions"))
        val first = frame("我希望参与，又感觉没有被理解")
        val feeling = JSONObject().put("op", "appraise").put("id", "feeling").put("expected_version", 0)
            .put("category_ref", "foundation:feeling:open").put("intensity", 0.7).put("importance", "影响讨论")
            .put("long_term_impact", "需要进一步理解").put("attention", "foreground").put("status", "processing")
            .put("understanding", "这次有些失落").put("basis", "input").put("reason", "对本次体验的判断")
            .put("evidence", JSONArray().put(first.eventIds.first()))
        val direction = JSONObject().put("kind", "direction").put("id", "expression").put("expected_version", 0)
            .put("text", "希望把自己的想法表达清楚").put("scope", "表达方式").put("uncertainty", "方法还需要验证")
            .put("status", "active").put("evidence", JSONArray().put(first.eventIds.first()))
        submitFields(first, JSONObject().put("life", JSONArray().put(life(first, 0, "occurrence", "我想参与讨论")).put(direction))
            .put("episodes", JSONArray().put(feeling)))
        var read = frame("她解释是因为另一种表达更清楚，我也愿意调整", true)
        read = nativeInnerRead(context, read, "episode", "feeling")
        read = nativeInnerRead(context, read, "direction", "expression")
        fun ref(kind: String, id: String) = JSONObject().put("kind", kind).put("id", id).put("version", 1)
        val union = JSONObject().put("id", "participation-change").put("expected_version", 0)
            .put("members", JSONArray().put(ref("experience", "participation")).put(ref("episode", "feeling")).put(ref("direction", "expression")))
            .put("objects", JSONArray()).put("evidence", JSONArray().put(read.eventIds.first()))
            .put("interpretation", "新的解释改变了旧事的意义，想参与也可以通过改善表达实现")
            .put("decision", "认真听解释，并尝试表达得更清楚").put("status", "active")
            .put("effects", JSONArray()
                .put(JSONObject().put("from", "experience:participation").put("to", "episode:feeling").put("meaning", "理解解释后失落有所缓和"))
                .put(JSONObject().put("from", "episode:feeling").put("to", "direction:expression").put("meaning", "仍然在意，所以想改善交流"))
                .put(JSONObject().put("from", "direction:expression").put("to", "experience:participation").put("meaning", "参与可以有不同方式")))
        val explanation = life(read, 1, "explanation", "我仍希望参与，但不要求每件事排第一；可以改善表达")
            .put("related", JSONArray().put(ref("direction", "expression")))
        submitFields(read, JSONObject().put("life", JSONArray().put(explanation).put(JSONObject(direction.toString())
            .put("expected_version", 1).put("text", "下一次先听问题，再解释清楚").put("evidence", JSONArray().put(read.eventIds.first()))))
            .put("episodes", JSONArray().put(JSONObject(feeling.toString()).put("expected_version", 1).put("intensity", 0.2)
                .put("understanding", "理解后有所缓和，也保留参与愿望").put("evidence", JSONArray().put(read.eventIds.first()))))
            .put("unions", JSONArray().put(union)))
        repeat(3) {
            val next = frame("再回顾参与讨论", true, otherWindow)
            assertTrue(next.materialSources.values.joinToString().contains("不要求每件事排第一"))
        }
        assertEquals(1, saved().getJSONObject("content").getInt("recorded_occurrences"))
        assertEquals(2, saved().getInt("version"))
        val emotion = states.inspectCategory(role, chat, "episode", "feeling", 0).getJSONObject("item")
        assertEquals(2, emotion.getInt("version"))
        assertEquals(0.2, emotion.getJSONObject("content").getDouble("intensity"), 0.0)
        val shared = states.inspectCategory(role, chat, "union", "participation-change", 0).getJSONObject("item")
        assertEquals(3, shared.getJSONObject("content").getJSONArray("transitions").length())
        assertEquals(3, shared.getJSONObject("content").getJSONArray("effects").length())
        val diagnostic = com.ai.assistance.operit.core.experience.RequestDiagnostics(context).read(chat, 100, role)!!
        assertTrue(diagnostic, diagnostic.contains("subject_writeback"))
        assertTrue(diagnostic, diagnostic.contains("committed"))
        assertTrue(diagnostic, diagnostic.contains("semantic_revision"))
    }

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

    @Test fun changingNotebookAndEventIdsCannotCountTheSameSourceTwice(): Unit = runBlocking {
        val f = frame("一起吃了肠粉，然后看了电影")
        val one = life(f, 0, "occurrence", "一起吃早餐")
        val duplicate = life(f, 0, "occurrence", "同一次早餐", "another-id").put("id", "another-notebook")
        try {
            submitFields(f, JSONObject().put("life", JSONArray().put(one).put(duplicate)))
            fail("same source must not count twice")
        } catch (issue: InternalStateReportIssue) {
            assertEquals("EVENT_SOURCE_ALREADY_RECORDED", issue.rule)
        }
        assertTrue(states.inspectCategory(role, chat, "experience", "participation", 0).isNull("item"))
    }

    @Test fun separateExactAnchorsAllowTwoEventsInOneMessage(): Unit = runBlocking {
        val f = frame("一起吃了肠粉，然后看了电影")
        fun anchored(id: String, quote: String) = life(f, 0, "occurrence", quote, id).put("id", id).apply {
            getJSONObject("development").put("source_anchor", JSONObject().put("evidence", f.eventIds.first()).put("quote", quote))
        }
        submitFields(f, JSONObject().put("life", JSONArray().put(anchored("food", "一起吃了肠粉")).put(anchored("film", "看了电影"))))
        assertEquals(1, states.inspectCategory(role, chat, "experience", "food", 0).getJSONObject("item").getJSONObject("content").getInt("recorded_occurrences"))
        assertEquals(1, states.inspectCategory(role, chat, "experience", "film", 0).getJSONObject("item").getJSONObject("content").getInt("recorded_occurrences"))
    }

    @Test fun personOverviewTracksChangeAndCannotSwitchToAHomonym(): Unit = runBlocking {
        val first = frame("小林是同事，喜欢一起看电影")
        val identity = JSONObject().put("kind", "person").put("label", "小林").put("identity", "宠物医院的同事小林")
        submit(first, life(first, 0, "occurrence", "小林是同事，喜欢电影").put("subject", identity))
        val next = frame("小林最近改看纪录片", true)
        submit(next, life(next, 1, "explanation", "小林最近更喜欢纪录片" + "，还有许多当前细节".repeat(180)))
        val c = saved().getJSONObject("content")
        assertEquals(2, c.getJSONArray("trajectory").length())
        assertEquals("宠物医院的同事小林", c.getJSONObject("subject").getString("identity"))
        assertEquals("小林是同事，喜欢电影", c.getJSONArray("trajectory").getJSONObject(0).getString("understanding"))
        val recalled = frame("你还记得小林吗", window = otherWindow).materialSources.values.joinToString()
        assertTrue(recalled, recalled.contains("小林是同事，喜欢电影"))
        assertTrue(recalled, recalled.contains("小林最近更喜欢纪录片"))
        assertTrue(recalled, recalled.contains("recorded_at不是发生时间"))
        val other = frame("另外一个小林是邻居", true)
        try {
            submit(other, life(other, 2, "explanation", "小林是邻居").put("subject", JSONObject(identity.toString()).put("identity", "邻居小林")))
            fail("different person")
        } catch (issue: InternalStateReportIssue) { assertEquals("SUBJECT_IDENTITY_CHANGED", issue.rule) }
        assertEquals(2, saved().getInt("version"))
    }

    @Test fun sameSituationCountsOnlyVerifiedMatchesAndLetsCounterexamplesReviseExpectations(): Unit = runBlocking {
        val whenSharing = "认真分享研究受挫时被取笑"
        suspend fun record(version: Int, event: String, message: String, kind: String, bearing: String? = null,
                           happenedAt: Long? = null, prediction: String? = null) {
            val f = frame(message, read = version > 0, window = if (version % 2 == 0) chat else otherWindow)
            val report = life(f, version, kind, "我的理解仍可调整", event)
            if (version == 0) report.put("situation", whenSharing)
            if (prediction != null) report.put("expectation", prediction)
            val development = report.getJSONObject("development").put("observation", message)
            if (bearing != null) development.put("bearing", bearing)
            if (happenedAt != null) development.put("happened_at", happenedAt)
            submit(f, report)
        }
        fun summary() = saved().getJSONObject("content").getJSONObject("situation_summary")
        val times = listOf(100L, 500L, 200L, 400L, 300L)
        times.forEachIndexed { index, at ->
            record(index, "event-$index", "第${index + 1}条独立原话", "occurrence", "similar", at)
        }
        record(5, "event-2", "我想起那次了", "recall", prediction = "下次可能会犹豫要不要分享")
        record(6, "event-2", "我没开口，并不知道她会怎么回应", "uncertain")
        record(7, "joke", "开玩笑时都能接受的称呼", "occurrence", "other", 600L)
        assertEquals(5, summary().getInt("similar"))
        assertEquals(6, saved().getJSONObject("content").getInt("recorded_occurrences"))
        val recent = summary().getJSONArray("similar_examples")
        assertEquals(listOf(500L, 400L, 300L), (0 until recent.length()).map { recent.getJSONObject(it).getLong("happened_at") })
        record(8, "support", "这次她耐心听我说完", "occurrence", "contrast", 700L)
        assertTrue(summary().getBoolean("review_needed"))
        assertEquals(1, summary().getInt("contrast"))
        record(9, "event-1", "那次后来道歉了", "repair", prediction = "我可以再试着分享")
        assertFalse(summary().has("review_needed"))
        val next = frame("分享研究受挫", window = otherWindow)
        val visible = next.materialSources.values.joinToString()
        assertTrue(visible, visible.contains("我可以再试着分享"))
        assertTrue(visible, visible.contains("这次她耐心听我说完"))
        assertTrue(visible, visible.contains("那次后来道歉了"))
        assertEquals(5, summary().getInt("similar"))
        // Simulate an offline device receiving only the current version through sync.
        val copy = java.io.File(context.cacheDir, "received-${java.util.UUID.randomUUID()}.sqlite")
        InternalStateArchive(copy, "internal-state:$role").use { other ->
            other.receiveCurrent("experience", "participation", null, saved())
            assertNotNull(other.experienceOccurrence("participation", "event-1"))
            val point = requireNotNull(other.experienceClassification("participation", "event-1"))
            assertEquals("similar", point.getString("bearing"))
            assertNotNull(other.experienceSource(point.getString("event_fingerprint")))
            assertNull(other.experienceClassification("participation", "absent"))
        }
        // Correct an old occurrence that has rotated out of the brief. Reapplying
        // a correction cannot subtract twice, and restoring it uses the last classification.
        record(10, "event-0", "核实为重复记载", "correction", "duplicate")
        record(11, "event-0", "仍是那次重复记载", "correction", "duplicate")
        assertEquals(4, summary().getInt("similar"))
        assertEquals(6, saved().getJSONObject("content").getInt("recorded_occurrences"))
        record(12, "event-0", "新材料确认另有其事，但不是取笑", "correction", "other")
        assertEquals(4, summary().getInt("similar"))
        assertEquals(7, saved().getJSONObject("content").getInt("recorded_occurrences"))
    }

    @Test fun noFabricatedOccurrenceFromAConcernOrRegeneratedReply(): Unit = runBlocking {
        val original = "今天分享研究时我确实又开了这个玩笑"
        val timestamp = System.currentTimeMillis() - 200
        states.event(role, chat, "message:$chat:user:$timestamp", "user_message", original, contactAt = timestamp)
        val first = frame(original)
        val row = life(first, 0, "occurrence", "我在意这个玩笑").put("situation", "分享研究时的玩笑")
        row.getJSONObject("development").put("bearing", "similar")
        submit(first, row)
        val replay = frame(original, true)
        try {
            submit(replay, life(replay, 1, "occurrence", "重复生成时换了编号", "new-id"))
            fail("one stored input became two occurrences")
        } catch (issue: InternalStateReportIssue) { assertEquals("EVENT_SOURCE_ALREADY_RECORDED", issue.rule) }
        val worry = frame("担心还会发生", true)
        val hypothetical = life(worry, 1, "uncertain", "猜测").apply { getJSONObject("development").put("bearing", "similar") }
        try {
            submit(worry, hypothetical)
            fail("an uncertainty was classified as another occurrence")
        } catch (issue: InternalStateReportIssue) { assertEquals("CLASSIFY_OCCURRENCE", issue.rule) }
        assertEquals(1, saved().getJSONObject("content").getJSONObject("situation_summary").getInt("similar"))
    }
}
