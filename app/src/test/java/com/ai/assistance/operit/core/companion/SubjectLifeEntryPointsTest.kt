package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Simulated model responses; actual report parsing, request preparation and archive are used. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SubjectLifeEntryPointsTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String
    @Before fun setup() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        // Robolectric creates a new Application per method. Do not let a singleton
        // inspect the previous Application's enabled-state preferences during migration.
        CharacterCardManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "生活测试", characterSetting = "初始参考"))
        InternalStateStore(context).configure(role, true)
        DreamSettings(context).saveTrigger(role, DreamTrigger.SUBJECT)
        val c = ChatHistory(title = "私聊", messages = emptyList(), characterCardId = role)
        ChatHistoryManager.getInstance(context).saveChatHistory(c)
        chat = c.id
        AssistantWindowRouter.selected(context, c)
    }
    @Test fun existingInternalCapabilityGainsLifeControlOnceAndRespectsLaterDeselection() = runBlocking {
        val cards = CharacterCardManager.getInstance(context)
        val other = cards.createCharacterCard(CharacterCard("", "已有助手"))
        val original = cards.getCharacterCard(other)
        cards.updateCharacterCard(original.copy(toolAccessConfig = original.toolAccessConfig.copy(
            enabled = true, allowedBuiltinTools = listOf("companion_internal_state", "sleep"))))
        InternalStateStore(context).configure(other, true)
        cards.ensureIndependentSettings(other)
        assertTrue(cards.getCharacterCard(other).toolAccessConfig.toString(),
            "companion_life" in cards.getCharacterCard(other).toolAccessConfig.allowedBuiltinTools)
        assertTrue("sleep" in cards.getCharacterCard(other).toolAccessConfig.allowedBuiltinTools)
        cards.setToolSelected(other, "builtin", "companion_life", false)
        cards.ensureIndependentSettings(other)
        assertFalse("companion_life" in cards.getCharacterCard(other).toolAccessConfig.allowedBuiltinTools)
    }

    private suspend fun adopt(fields: JSONObject) {
        val request = InnerStructureContext.prepare(context, role, chat, true, input = "当前生活选择")
        val f = requireNotNull(request.internalStateFrame)
        commit(f, fields)
    }
    private suspend fun commit(f: InternalStateFrame, fields: JSONObject) {
        val report = JSONObject().put("frame_id", f.id).put("updates", JSONArray()).put("create", JSONArray())
        fields.keys().forEach { report.put(it, fields.get(it)) }
        val parser = InternalStateReportStream()
        parser.append("<operit_state_report>$report</operit_state_report>正文")
        parser.finish()
        InnerStructureContext.submit(context, f, requireNotNull(parser.report))
    }
    private fun rest(plan: JSONObject? = null): JSONObject = JSONObject().put("rest", JSONObject()
        .put("expected_version", 0).put("state", "resting").put("mode", "sleep")
        .put("until", System.currentTimeMillis() + 3_600_000).put("meaning", "暂停一会儿，之后再接上")
        .put("evidence", JSONArray()).apply { if (plan != null) put("dream_plan", plan) })

    @Test fun restartRespectsSleepAndDeliversOnceToTheOriginalPrivateChat(): Unit = runBlocking {
        val prefs = context.getSharedPreferences("assistant_restart_local", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("role", role).commit()
        val life = SubjectLife(context)
        adopt(rest())
        val at = System.currentTimeMillis()
        assertTrue(AppRestart.register(context, AppRestart.BACK, at))
        assertTrue(AppRestart.register(context, AppRestart.REMOVED, at + 20))
        val ticket = requireNotNull(prefs.getString("id", null))
        assertNull(life.next(role, chat, at + 3_000))
        assertEquals(ticket, prefs.getString("id", null))
        adopt(JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "继续清醒活动").put("evidence", JSONArray())))
        assertNull(AppRestart.pending(context, role, "unrelated", at + 4_000))
        assertNull(AppRestart.pending(context, "other", chat, at + 4_000))
        assertNull(AppRestart.pending(context, role, chat, at + 2_999))
        val work = requireNotNull(life.next(role, chat, at + 3_000))
        assertEquals(ticket, work.id)
        assertTrue(work.text, AppRestart.BACK in work.text)
        assertTrue(AppRestart.authorized(context, role, chat, ticket))
        assertNull(work.activity)
        life.finish(work, "interrupted")
        val retry = requireNotNull(life.next(role, chat, at + 3_500))
        assertEquals(ticket, retry.id)
        assertTrue(AppRestart.consume(context, retry.id))
        assertFalse(AppRestart.consume(context, ticket))
        life.finish(retry, "completed")
        assertNull(AppRestart.pending(context, role, chat, at + 4_000))
        prefs.edit().clear().commit()
        assertFalse(AppRestart.authorized(context, role, chat, ticket))
    }

    @Test fun pausedAutomationDoesNotTrapOrdinaryMessagesOrRewriteRest() = runBlocking {
        adopt(rest())
        val life = SubjectLife(context)
        val preferences = CompanionStore(context).preferences
        preferences.edit().putBoolean("autonomous_enabled", false).commit()
        assertFalse(life.defer(role, chat, "input:paused", "user_message", "新消息"))
        assertEquals("resting", life.rest(role)!!.getJSONObject("content").getString("state"))
        preferences.edit().putBoolean("autonomous_enabled", true).commit()
        assertTrue(life.defer(role, chat, "input:enabled", "user_message", "遵循原休息安排"))
    }

    @Test fun sleepBuffersEventsAndOnlyDispatchesTheChosenEndOnce() = runBlocking {
        adopt(rest())
        val life = SubjectLife(context)
        repeat(12) { assertTrue(life.defer(role, chat, "book-$it", "study", "第${it}条批注")) }
        assertTrue(life.defer(role, chat, "book-0", "study", "第0条批注"))
        assertEquals(12L, CompanionStore(context).activityCount(role, "life_event", "pending"))
        assertNull(life.next(role, chat, System.currentTimeMillis()))
        val due = life.rest(role)!!.getJSONObject("content").getLong("until")
        assertNotNull(life.next(role, chat, due))
        assertNull(SubjectLife(context).next(role, chat, due + 1))
        assertEquals(12L, CompanionStore(context).activityCount(role, "life_event", "pending"))
        assertEquals("resting", life.rest(role)!!.getJSONObject("content").getString("state"))
    }
    @Test fun wakeChoiceHasCurrentReadProofAndPersistsAfterToolContinuation() = runBlocking {
        val choice = rest(JSONObject().put("steps", 3))
        choice.getJSONObject("rest").put("meaning", "保留完整休息理由".repeat(2000))
        adopt(choice)
        val life = SubjectLife(context)
        val end = life.rest(role)!!.getJSONObject("content").getLong("until")
        val wake = requireNotNull(life.next(role, chat, end))
        assertFalse(wake.text.contains("source_bindings"))
        assertTrue(wake.text.length < 700)
        val request = InnerStructureContext.prepare(context, role, chat, true, input = wake.text)
        val f = requireNotNull(request.internalStateFrame)
        val control = JSONObject(requireNotNull(f.materialSources["material:rest:current:1"]))
        assertEquals(1, control.getJSONObject("locator").getInt("version"))
        assertTrue(control.getBoolean("control_state"))
        assertTrue(control.getString("text").length < 800)
        assertTrue(life.rest(role)!!.getJSONObject("content").getString("meaning").length > 10_000)
        val fields = JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "梦结束后，我决定醒来并告诉园园").put("evidence", JSONArray().put(f.eventIds.first())))
        // Reproduce the reported rejection: a notice/version inferred from a dream is not
        // itself a current rest read. The production composer must supply that read.
        try {
            commit(f.copy(materialSources = f.materialSources.filterKeys { !it.startsWith("material:rest:") }), fields)
            fail("Unread rest version must not be silently adopted")
        } catch (failure: InternalStateReportIssue) {
            assertEquals("ISR_UNREAD_VERSION", failure.code)
            assertEquals("rest.expected_version", failure.path)
        }
        val fresh = InnerStructureContext.prepare(context, role, chat, true, input = wake.text)
        var turns = com.ai.assistance.operit.core.chat.CurrentRequestContext.stage(
            listOf(com.ai.assistance.operit.core.chat.hooks.PromptTurn(com.ai.assistance.operit.core.chat.hooks.PromptTurnKind.USER, wake.text)), fresh)
        repeat(2) {
            turns = SubjectToolMaterials.attach(turns + com.ai.assistance.operit.core.chat.hooks.PromptTurn(
                com.ai.assistance.operit.core.chat.hooks.PromptTurnKind.TOOL_RESULT, "已读取梦中步骤$it", "companion_internal_state"), end + it)
        }
        val afterTools = requireNotNull(com.ai.assistance.operit.core.chat.CurrentRequestContext.internalStateFrame(turns))
        fields.getJSONObject("rest").put("evidence", JSONArray().put(afterTools.eventIds.first()))
        commit(afterTools, fields)
        life.finish(wake, "completed")
        val reopened = SubjectLife(context).rest(role)!!
        assertEquals(2, reopened.getInt("version"))
        assertEquals("awake", reopened.getJSONObject("content").getString("state"))
        assertEquals("空闲", SubjectRestPolicy.label(reopened.getJSONObject("content"), null, end + 1))
        assertNull(SubjectLife(context).next(role, chat, end + 1))
    }
    @Test fun anExistingEngineWindowDoesNotStartASecondLocalLifeRunner() = runBlocking {
        adopt(rest(JSONObject().put("steps", 2)))
        val life = SubjectLife(context)
        val end = life.rest(role)!!.getJSONObject("content").getLong("until")
        com.ai.assistance.operit.core.engine.EngineWindow(context).bind(role, "existing-subject", false, emptySet())
        assertNull(life.next(role, chat, end + 1))
        assertFalse(life.defer(role, chat, "external-input", "user_message", "原入口继续处理"))
        assertEquals(0L, CompanionStore(context).activityCount(role, "life_run", "technical"))
        // Preserve the dormant arrangement; do not rewrite the existing subject state.
        assertEquals("sleep", CategoryEvents.row(InternalStateStore(context).read(role), "rest", "current")!!
            .getJSONObject("content").getString("mode"))
    }
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun dreamRecoveryReadsRestBeforeWritingAndOnlyRetriesTheCurrentSleep() = runBlocking {
        adopt(rest(JSONObject().put("steps", 2)))
        val store = CompanionStore(context)
        val session = SubjectLife(context).rest(role)!!.getJSONObject("content").getString("session_id")
        fun seed(id: String, status: String, sleep: String, retries: Int = 0) {
            store.activityWrite(role, "dream_process", id, "pending") {
                JSONObject().put("id", id).put("parent", "pending").put("status", status)
                    .put("rest_session", sleep).put("retry_count", retries)
            }
        }
        seed("current", "running", session)
        seed("previous", "resume_claimed", "older-sleep")
        seed("exhausted", "resume_claimed", session, DreamContinuation.MAX_RETRIES)
        fun read(id: String) = store.activityRead(role, "dream_process", id)!!
        SubjectLife(context).recover(role)
        val recovered = read("current")
        assertEquals("interrupted", recovered.getString("status"))
        assertEquals("process_recreated", recovered.getString("end_reason"))
        assertTrue(recovered.getLong("next_retry_at") >= recovered.getLong("stopped_at") + DreamContinuation.RETRY_DELAY)
        for (id in listOf("previous", "exhausted")) {
            assertEquals("interrupted", read(id).getString("status"))
            assertFalse(read(id).has("next_retry_at"))
        }
        SubjectLife(context).recover(role)
        assertEquals(recovered.getInt("version"), read("current").getInt("version"))
    }

    @Test fun pauseWithMissingOriginalExplainsTheMissingRecordAndDoesNotRecreateIt() {
        val life = SubjectLife(context)
        val error = assertThrows(IllegalArgumentException::class.java) {
            life.chooseActivity(role, "missing", "pause", "稍后再读", chat = chat)
        }
        assertTrue(error.message.orEmpty().contains("原活动不存在"))
        assertNull(CompanionStore(context).activityRead(role, "life_activity", "missing"))
    }

    @Test fun acceptedMessagesSurviveReopenAndClaimIsIdempotent() {
        val inbox = SubjectMessageInbox(context)
        val accepted = inbox.accept(role, chat, "input-one", "自己的原始消息", emptyList())
        assertEquals(accepted.getLong("timestamp"), SubjectMessageInbox(context).accept(role, chat, "input-one", "自己的原始消息", emptyList()).getLong("timestamp"))
        assertTrue(inbox.claim(role, "input-one"))
        assertFalse(inbox.claim(role, "input-one"))
        SubjectLife(context).recover(role)
        assertEquals("unknown", inbox.read(role, "input-one").getString("status"))
        assertFalse(inbox.claim(role, "input-one"))
    }
    @Test fun concurrentDeliveryOfOneInputKeepsOneReceiptAndOneClaim() = runBlocking {
        val receipts = (0 until 12).map {
            async(Dispatchers.IO) { SubjectMessageInbox(context).accept(role, chat, "concurrent-input", "同一条输入", emptyList()) }
        }.awaitAll()
        assertEquals(1, receipts.map { it.getLong("timestamp") }.distinct().size)
        val claims = (0 until 12).map {
            async(Dispatchers.IO) { SubjectMessageInbox(context).claim(role, "concurrent-input") }
        }.awaitAll()
        assertEquals(1, claims.count { it })
        assertEquals(1L, CompanionStore(context).activityCount(role, "message_inbox", "pending"))
        SubjectLife(context).recover(role)
        assertEquals("unknown", SubjectMessageInbox(context).read(role, "concurrent-input").getString("status"))
        assertNull(SubjectMessageInbox(context).next(role))
    }
    private fun dreamResponse(raw: String, text: String, outcome: String = "continue") = JSONObject()
        .put("actor", if (JSONObject(raw).has("subject_material")) "subject" else "environment")
        .put("outcome", outcome).put("text", text).toString()

    private fun fullLength(plan: JSONObject): kotlin.random.Random = kotlin.random.Random((0..1000).first {
        DreamDesign.draw(plan, kotlin.random.Random(it)).getInt("interactions") == plan.getInt("steps").coerceAtLeast(3)
    })

    @Test fun dreamAlternatesEnvironmentAndSubjectWithoutRealToolsAndReachesLaterRequest() = runBlocking {
        adopt(rest(JSONObject().put("steps", 2).put("tone", "复杂恐惧").put("form", "跳跃")))
        val work = requireNotNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        assertTrue(work.dream)
        val requests = mutableListOf<Pair<String, JSONObject>>()
        ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { system, raw, partial ->
            val input = JSONObject(raw)
            assertTrue("Narrative plus sources stay bounded", SubjectMaterialBudget.estimate(raw) <= 2048 + 8192)
            val sources = input.getJSONObject(if (input.has("subject_material")) "subject_material" else "dream_ingredients")
            assertTrue("Source lanes still share the default material budget", SubjectMaterialBudget.estimate(sources.toString()) <= 2048)
            requests += system to input
            val text = if (input.has("subject_material")) "我先走近看看，同时仍有些犹豫。" else "眼前是一道没见过的门，里面传来不确定的声音。"
            val response = dreamResponse(raw, text)
            partial(response)
            response
        }, random = fullLength(JSONObject(work.text)))
        assertEquals(6, requests.size)
        assertEquals("眼前是一道没见过的门，里面传来不确定的声音。", requests[2].second.getString("previous_own_fragment"))
        assertEquals("我先走近看看，同时仍有些犹豫。", requests[2].second.getString("previous_fragment"))
        assertEquals("我先走近看看，同时仍有些犹豫。", requests[3].second.getString("previous_own_fragment"))
        assertFalse(requests[0].second.has("subject_material"))
        assertTrue(requests[1].second.has("subject_material"))
        assertEquals("我先走近看看，同时仍有些犹豫。", requests[2].second.getString("previous_fragment"))
        val stored = CompanionStore(context).activityRead(role, "dream_process", work.id)!!
        assertEquals("completed", stored.getString("status"))
        assertEquals("DREAM_NOT_REALITY", stored.getString("reality"))
        InternalStateStore(context).materialBudget(role, chat, 16384)
        val later = InnerStructureContext.prepare(context, role, chat, true, input = "醒来后想接上之前的事")
        assertTrue(later.state.contains("dream_index"))
        assertEquals(0, InternalStateStore(context).inspectCategory(role, chat, "action", null, 0).getJSONArray("items").length())
    }

    @Test fun startledAwakeningShowsAllCompletedScenesWithoutWaitingForThePlan() = runBlocking {
        adopt(rest(JSONObject().put("steps", 3)))
        val life = SubjectLife(context)
        val work = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
            if (JSONObject(raw).has("subject_material")) dreamResponse(raw, "我惊醒了。", "startled_awake")
            else dreamResponse(raw, "山上忽然传来一声响雷。")
        })
        val awake = requireNotNull(life.rest(role))
        assertEquals("awake", awake.getJSONObject("content").getString("state"))
        val recall = requireNotNull(DreamRecall(context).pending(role, awake))
        assertEquals("full", recall.getString("recall_mode"))
        assertTrue(recall.getString("text").contains("一声响雷"))
        assertTrue(recall.getString("text").contains("我惊醒了"))
        assertFalse(recall.getBoolean("more"))
    }

    @Test fun fullRecallAdvancesAcrossUnicodePageBoundariesWithoutRepeatingText() {
        val full = "雨🌧️".repeat(13000)
        val result = StringBuilder()
        while (result.length < full.length) {
            val page = DreamRecall.page(full, result.length)
            assertTrue(page.isNotEmpty())
            assertFalse(Character.isHighSurrogate(page.last()))
            result.append(page)
        }
        assertEquals(full, result.toString())
    }

    @Test fun shortDreamGivesThreeSubjectTurnsEvenWhenEachEnvironmentSceneEnds() = runBlocking {
        adopt(rest(JSONObject().put("steps", 1).put("theme_mode", "single")))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        var subjectTurns = 0
        ParticipatoryDreams(context).run(work, model = ParticipatoryDreams.Model { _, raw, _ ->
            val input = JSONObject(raw)
            if (input.has("subject_material")) {
                subjectTurns++
                assertEquals(subjectTurns, input.getInt("turn"))
                dreamResponse(raw, "我听着雨声，走到窗边，伸手触到木窗框。")
            } else dreamResponse(raw, "雨声停了，窗外亮起一盏灯。", "end")
        }, random = fullLength(JSONObject(work.text)))
        assertEquals(3, subjectTurns)
        val archived = DreamArchive(context).detail(role, "dream_process", work.id)!!
        assertEquals(6, archived.getJSONArray("segments").length())
        assertEquals(3, archived.getInt("subject_turns"))
    }

    @Test fun configuredLongDreamKeepsAllTurnsAndNeverAddsUserConfigurationMetadataToCalls() = runBlocking {
        val now = System.currentTimeMillis()
        val local = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault())
        val night = if (local.hour < 12) local.toLocalDate().minusDays(1) else local.toLocalDate()
        val settings = DreamNightPreset(context)
        val material = "雨夜旧书店，窗沿一杯温茶，书页带着木头的气味。"
        settings.save(role, night, material, "日常", "heavy", "long", now)
        adopt(rest(JSONObject().put("steps", 1).put("theme_mode", "multiple").put("theme_count", 3)))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        var subjectTurns = 0
        ParticipatoryDreams(context).run(work, model = ParticipatoryDreams.Model { system, raw, _ ->
            val input = JSONObject(raw)
            if (input.has("subject_material")) {
                subjectTurns++
                assertFalse(input.has("dream_design"))
                assertFalse(input.has("total_turns"))
                assertFalse(raw.contains(material))
            } else {
                val design = input.getJSONObject("dream_design")
                assertEquals(6, input.getInt("total_turns"))
                assertEquals(material, design.getJSONObject("anchor").getString("material"))
                assertEquals("long", design.getString("rhythm"))
                assertEquals("heavy", design.getString("intensity"))
            }
            assertFalse((system + raw).contains("预定"))
            assertFalse(raw.contains("saved_at"))
            dreamResponse(raw, "灯光映着潮湿窗框，茶香飘过来，我听见翻书的声音。")
        })
        assertEquals(6, subjectTurns)
        assertEquals("used", settings.read(role)!!.getString("status"))
        val archived = DreamArchive(context).detail(role, "dream_process", work.id)!!
        assertEquals(12, archived.getJSONArray("segments").length())
        assertEquals("heavy", archived.getJSONObject("design").getString("intensity"))
        assertNull(settings.claim(role, "another-process", now, now))
        assertNull(SubjectLife(context).next(role, chat, now))
    }
    @Test fun roundDirectionsStayPrivateAndResumeTheSameBoxWithoutRewritingSubjectChoices() = runBlocking {
        val directions = mapOf(1 to "节点一：温暖的日常，自由发挥", 2 to "节点二：依据主体实际行动，写完三天经过", 4 to "未启用的隐藏草稿")
        val settings = DreamNightPreset(context)
        settings.save(role, null, "", "日常", "normal", "custom", interactions = 3, roundDirections = directions)
        adopt(rest(JSONObject().put("theme_mode", "single")))
        val life = SubjectLife(context)
        val store = CompanionStore(context)
        val work = life.next(role, chat, System.currentTimeMillis())!!
        var now = System.currentTimeMillis()
        var failOnce = true
        val sceneTurns = mutableListOf<Int>()
        var subjectTurns = 0
        val model = ParticipatoryDreams.Model { _, raw, _ ->
            val input = JSONObject(raw)
            val turn = input.getInt("turn")
            if (input.has("subject_material")) {
                subjectTurns++
                assertFalse(input.has("dream_design"))
                directions.values.forEach { assertFalse(raw.contains(it)) }
                dreamResponse(raw, if (turn == 1) "我不等了，已经回家，开门见到她还活着。" else "我感受着眼前发生的事。")
            } else {
                sceneTurns += turn
                val projected = input.getJSONObject("dream_design")
                val direction = projected.getString("round_direction")
                assertFalse(projected.getJSONObject("anchor").has(DreamRoundDirections.FIELD))
                if (turn <= 2) assertEquals(directions.getValue(turn), direction)
                else assertTrue(direction.startsWith("自由发挥"))
                directions.filterKeys { it != turn }.values.forEach { assertFalse(raw.contains(it)) }
                assertFalse(raw.contains("已替换的下次安排"))
                if (turn == 2) {
                    assertEquals("我不等了，已经回家，开门见到她还活着。", input.getString("previous_fragment"))
                    if (failOnce) { failOnce = false; error("临时断网") }
                }
                dreamResponse(raw, "窗外的光线发生了变化。")
            }
        }
        try { ParticipatoryDreams(context).run(work, model, clock = { now }); fail("应在第二轮场景暂停") }
        catch (_: IllegalStateException) { }
        val stopped = store.activityRead(role, "dream_process", work.id)!!
        assertEquals(2, stopped.getInt("next_step"))
        val originalReply = store.activityRead(role, "dream_step", work.id + ":1").toString()
        settings.save(role, null, "", "日常", "normal", "custom", interactions = 1,
            roundDirections = mapOf(1 to "已替换的下次安排"))
        now = stopped.getLong("next_retry_at")
        ParticipatoryDreams(context).run(life.next(role, chat, now)!!, model, clock = { now })
        assertEquals(listOf(1, 2, 2, 3), sceneTurns)
        assertEquals(3, subjectTurns)
        assertEquals(originalReply, store.activityRead(role, "dream_step", work.id + ":1").toString())
        val completed = store.activityRead(role, "dream_process", work.id)!!
        assertEquals("planned_turns_reached", completed.getString("end_reason"))
        assertEquals(6, completed.getInt("next_step"))
        assertFalse(DreamProjection.subjectRecord(completed).toString().contains("节点二"))
        assertEquals("pending", settings.read(role)!!.getString("status"))
    }

    @Test fun refusalIsNotCompletedAndExplicitRetryRetainsTheDrawAndIngredients() = runBlocking {
        adopt(rest(JSONObject().put("steps", 2).put("theme_mode", "multiple").put("theme_count", 2)))
        val life = SubjectLife(context)
        val work = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        var scenes = 0
        var participants = 0
        try {
            ParticipatoryDreams(context).run(work,
                model = ParticipatoryDreams.Model { _, raw, _ -> participants++; dreamResponse(raw, "该模型无法生成本步。", "unavailable") },
                environmentModel = ParticipatoryDreams.Model { system, raw, _ ->
                    scenes++; assertTrue(system.contains("固定职能")); assertFalse(system.contains("你是生活测试"))
                    dreamResponse(raw, "门外是正在落雪的街道。")
                }, random = fullLength(JSONObject(work.text)))
            fail("a refusal must not complete the dream")
        } catch (_: IllegalStateException) { }
        val store = CompanionStore(context)
        val stopped = store.activityRead(role, "dream_process", work.id)!!
        val draw = stopped.getJSONObject("design").toString()
        val ingredients = stopped.getJSONObject("ingredients").toString()
        assertEquals("refused", stopped.getString("status"))
        assertEquals(1, stopped.getInt("next_step"))
        assertEquals("refused", store.activityRead(role, "dream_step", "${work.id}:1")!!.getString("status"))
        assertEquals(1, scenes); assertEquals(1, participants)
        assertFalse(ParticipatoryDreams.materials(context, role).single().getString("text").contains("该模型无法生成"))
        assertNull(life.next(role, chat, System.currentTimeMillis()))
        life.recover(role)
        life.dreamChoice(role, work.id, "retry_step", "核对实际中断，只重试未完成的一步")
        val resume = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        val nextScenes = mutableListOf<String>()
        val bugs = com.ai.assistance.operit.util.BugNotebook(context)
        val pending = bugs.report("梦境", "活动失败，已跳过", "临时错误", role, chat, work.id, feedback = true)
        val other = bugs.report("梦境", "活动失败，已跳过", "临时错误", role, chat, work.id + ":part2", feedback = true)
        ParticipatoryDreams(context).run(resume,
            model = ParticipatoryDreams.Model { _, raw, _ -> dreamResponse(raw, "我沿着灯光往前走。") },
            environmentModel = ParticipatoryDreams.Model { _, raw, _ -> nextScenes += raw; dreamResponse(raw, "路口出现了一间小屋。") },
            random = kotlin.random.Random(999))
        val ended = store.activityRead(role, "dream_process", work.id)!!
        assertEquals(draw, ended.getJSONObject("design").toString())
        assertEquals(ingredients, ended.getJSONObject("ingredients").toString())
        assertEquals("completed", ended.getString("status"))
        assertEquals(6, ended.getInt("next_step"))
        assertEquals(2, nextScenes.size)
        assertEquals(1, ended.getInt("manual_resume_count"))
        assertEquals(0, ended.optInt("retry_count"))
        assertFalse(ended.has("last_error"))
        assertTrue(DreamContinuation.outcome(ended).contains("续梦成功"))
        assertEquals(0L, bugs.get(pending.getString("id"))!!.getLong("feedback_pending"))
        assertEquals(1L, bugs.get(other.getString("id"))!!.getLong("feedback_pending"))
        val index = InternalStateStore(context).inspectCategory(role, chat, "dream", null, 0)
        val brief = index.getJSONObject("participatory_processes").getJSONArray("items").getJSONObject(0)
        assertEquals(work.id, brief.getString("id"))
        assertFalse(brief.has("ingredients"))
        // Model-facing retrieval hides host provenance even after an explicit retry.
        // Verify the completed dream stays readable and projection does not erase its saved materials.
        val detail = life.page(role, "dream_process", 0, work.id).getJSONObject("item")
        assertEquals(work.id, detail.getString("id"))
        assertEquals("completed", detail.getString("status"))
        assertFalse(detail.has("ingredients"))
        val visibleSteps = life.page(role, "dream_step", 0, work.id).getJSONArray("items")
        assertEquals(6, visibleSteps.length())
        val visibleText = (0 until visibleSteps.length()).map { i ->
            val step = visibleSteps.getJSONObject(i)
            assertFalse(step.has("input"))
            assertFalse(step.has("raw_response"))
            step.getString("text")
        }
        assertTrue("Completed scene remains readable", "门外是正在落雪的街道。" in visibleText)
        assertTrue("Retried subject response remains readable", "我沿着灯光往前走。" in visibleText)
        assertEquals(ingredients, store.activityRead(role, "dream_process", work.id)!!
            .getJSONObject("ingredients").toString())
    }

    @Test fun malformedCommentaryStaysDiagnosticAndNaturalSubjectEndingIsAllowed() = runBlocking {
        adopt(rest(JSONObject().put("steps", 3)))
        val life = SubjectLife(context)
        val work = life.next(role, chat, System.currentTimeMillis())!!
        try {
            ParticipatoryDreams(context).run(work, model = ParticipatoryDreams.Model { _, _, _ -> "An outside opinion, not a dream. <dream_end/>" })
            fail()
        } catch (_: DreamResponse.Invalid) { }
        val store = CompanionStore(context)
        assertEquals("invalid_response", store.activityRead(role, "dream_process", work.id)!!.getString("status"))
        assertEquals(0, store.activityRead(role, "dream_process", work.id)!!.getInt("next_step"))
        assertFalse(ParticipatoryDreams.materials(context, role).single().getString("text").contains("An outside opinion"))
        life.dreamChoice(role, work.id, "retry_step", "明确重试场景")
        val resume = life.next(role, chat, System.currentTimeMillis())!!
        ParticipatoryDreams(context).run(resume, model = ParticipatoryDreams.Model { _, raw, _ ->
            if (JSONObject(raw).has("subject_material")) dreamResponse(raw, "我决定结束这一场梦。", "end")
            else dreamResponse(raw, "窗前落着柔和的光。")
        })
        val finished = store.activityRead(role, "dream_process", work.id)!!
        assertEquals("completed", finished.getString("status"))
        assertEquals("subject_ended", finished.getString("end_reason"))
        assertEquals(2, finished.getInt("next_step"))
    }

    @Test fun sceneModelChoiceIsPerAssistantAndDoesNotRewriteTheSubjectModel() = runBlocking {
        val manager = com.ai.assistance.operit.data.preferences.ModelConfigManager(context)
        val id = manager.createConfig("梦境辅助测试")
        manager.saveModelConfig(requireNotNull(manager.getModelConfig(id)).copy(modelName = "scene-a,scene-b"))
        val before = CharacterCardManager.getInstance(context).getCharacterCard(role)
        val settings = DreamSettings(context)
        settings.save(role, DreamSettings.Binding(id, 1))
        assertEquals(DreamSettings.Binding(id, 1), DreamSettings(context).read(role))
        val other = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "另一个主体"))
        assertNull(settings.read(other))
        val after = CharacterCardManager.getInstance(context).getCharacterCard(role)
        assertEquals(before.chatModelConfigId, after.chatModelConfigId)
        assertEquals(before.chatModelIndex, after.chatModelIndex)
        settings.save(role, null)
        assertNull(settings.read(role))
    }

    @Test fun failedDreamKeepsPartialAndDoesNotAutomaticallyRunAgain() = runBlocking {
        adopt(rest(JSONObject().put("steps", 1)))
        val work = requireNotNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        try {
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, _, save -> save("记得窗边的一道光。"); error("network unavailable") })
            fail()
        } catch (_: IllegalStateException) { }
        assertEquals("记得窗边的一道光。", CompanionStore(context).activityRead(role, "dream_step", "${work.id}:0")!!.getString("raw_response"))
        val retained = ParticipatoryDreams.materials(context, role).single().getString("text")
        assertFalse(retained.contains("记得窗边的一道光。"))
        assertTrue(retained.contains("failed"))
        assertNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
    }

    @Test fun streamingCheckpointsDoNotBecomeDozensOfDreamHistoryCopies(): Unit = runBlocking {
        adopt(rest(JSONObject().put("steps", 1)))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, partial ->
            repeat(12) { partial("原始流式片段".repeat((it + 1) * 100)) }
            dreamResponse(raw, "这一段已经实际生成。")
        })
        for (i in 0..1) {
            val history = InternalStateStore(context).inspectCategory(role, chat, "category_versions", "dream_step:${work.id}:$i", 0)
                .getJSONArray("items")
            assertEquals(1, history.length())
            assertEquals("completed", history.getJSONObject(0).getString("status"))
        }
        val group = com.ai.assistance.operit.data.preferences.CharacterGroupCardManager.getInstance(context)
            .createCharacterGroupCard(com.ai.assistance.operit.data.model.CharacterGroupCard("", "群", members = listOf(com.ai.assistance.operit.data.model.GroupMemberConfig(role))))
        val groupChat = ChatHistory(title = "群", messages = emptyList(), characterGroupId = group)
        ChatHistoryManager.getInstance(context).saveChatHistory(groupChat)
        assertThrows(IllegalArgumentException::class.java) {
            InternalStateStore(context).inspectCategory(role, groupChat.id, "category_versions", "dream_step:${work.id}:0", 0)
        }
    }

    @Test fun chosenInterruptionPausesDreamAtStepBoundaryAndKeepsCompletedFragment() = runBlocking {
        adopt(rest(JSONObject().put("steps", 3)))
        val life = SubjectLife(context)
        val dream = life.next(role, chat, System.currentTimeMillis())!!
        var calls = 0
        try {
            ParticipatoryDreams(context).run(dream, ParticipatoryDreams.Model { _, raw, _ ->
                calls++
                life.requestWake(role, chat)
                dreamResponse(raw, "走廊尽头有一点灯光。")
            })
            fail("chosen interruption must pause before the next request")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(1, calls)
        assertEquals("completed", CompanionStore(context).activityRead(role, "dream_step", "${dream.id}:0")!!.getString("status"))
        assertEquals("interrupted", CompanionStore(context).activityRead(role, "dream_process", dream.id)!!.getString("status"))
        val interruption = life.next(role, chat, System.currentTimeMillis())!!
        assertFalse(interruption.dream)
        assertTrue(interruption.text.contains("user_wake_request"))
        assertNull(life.next(role, chat, System.currentTimeMillis()))
    }

    @Test fun missingConversationPreflightStopsAutomaticRetryWithoutLosingInput() = runBlocking {
        val inbox = SubjectMessageInbox(context)
        val original = inbox.accept(role, "deleted-chat", "stale", "不要丢掉这句话", emptyList())
        assertNull(ChatHistoryManager.getInstance(context).getChatMetadata("deleted-chat"))
        assertTrue(inbox.rejectQueued(role, "deleted-chat", "stale", "会话不存在"))
        val reopened = SubjectMessageInbox(context)
        assertNull(reopened.next(role))
        val saved = reopened.read(role, "stale")
        assertEquals("failed", saved.getString("status"))
        assertEquals("会话不存在", saved.getString("dispatch_error"))
        assertEquals(original.getString("text"), saved.getString("text"))
        assertEquals(original.getString("source_chat"), saved.getString("source_chat"))
        assertEquals(original.getLong("timestamp"), saved.getLong("timestamp"))
        assertFalse(reopened.rejectQueued(role, "deleted-chat", "stale", "会话不存在"))
        reopened.accept(role, chat, "valid", "有效会话的新消息", emptyList())
        assertEquals("valid", SubjectLife(context).next(role, chat, System.currentTimeMillis())!!.input!!.getString("id"))
    }

    @Test fun queueReceiptSurvivesReopenAndLateFailureWithoutLosingTheNextIdenticalMessage() {
        val a = InboxHandoff.id(chat, 41L)
        val b = InboxHandoff.id(chat, 42L)
        val original = "等一下，我还有一句"
        val receiver = SubjectMessageInbox(context)
        val accepted = receiver.accept(role, chat, a, original, emptyList(), interject = true)
        receiver.accept(role, chat, b, original, emptyList())
        val reopened = SubjectMessageInbox(context)
        assertTrue(reopened.read(role, a).getBoolean("interject"))
        val retry = reopened.accept(role, chat, a, original, emptyList(), interject = true)
        assertEquals(accepted.getLong("timestamp"), retry.getLong("timestamp"))
        assertTrue(reopened.claim(role, a))
        assertFalse(receiver.claim(role, a))
        reopened.finish(role, a, "saved")
        reopened.finish(role, a, "completed")
        for (stale in listOf("failed", "unknown", "queued", "saved")) receiver.finish(role, a, stale)
        assertEquals("completed", reopened.read(role, a).getString("status"))
        assertFalse(receiver.claim(role, a))
        assertEquals(b, reopened.next(role)!!.getString("id"))
        assertTrue(reopened.claim(role, b))
        reopened.finish(role, b, "failed")
        assertNull(receiver.next(role))
        receiver.finish(role, b, "queued")
        assertTrue(receiver.claim(role, b))
        receiver.finish(role, b, "unknown")
        reopened.finish(role, b, "queued")
        assertEquals("unknown", receiver.read(role, b).getString("status"))
        assertNull(receiver.next(role))
    }

    @Test fun latePreflightRejectionCannotResetAClaimedInput() {
        val inbox = SubjectMessageInbox(context)
        inbox.accept(role, chat, "claimed", "原文", emptyList())
        assertTrue(inbox.claim(role, "claimed"))
        assertFalse(inbox.rejectQueued(role, chat, "claimed", "旧请求的失败"))
        assertEquals("sending", inbox.read(role, "claimed").getString("status"))
        assertFalse(inbox.read(role, "claimed").has("dispatch_error"))
    }

    @Test fun earlierFailedInputsDoNotStarveNewInputAndCompletedInputDoesNotWakeTwice() = runBlocking {
        adopt(rest())
        val inbox = SubjectMessageInbox(context)
        repeat(12) { i ->
            inbox.accept(role, chat, "old-$i", "旧输入$i", emptyList())
            inbox.finish(role, "old-$i", "unknown")
        }
        val input = inbox.accept(role, chat, "next", "新输入", emptyList())
        SubjectLife(context).defer(role, chat, "input:next", "user_message", "新输入")
        assertEquals("next", inbox.next(role)!!.getString("id"))
        assertTrue(inbox.claim(role, "next"))
        inbox.finish(role, "next", "completed")
        assertFalse(inbox.claim(role, "next"))
        assertEquals(input.getLong("timestamp"), inbox.accept(role, chat, "next", "新输入", emptyList()).getLong("timestamp"))
        assertEquals("handled", CompanionStore(context).activityRead(role, "life_event", "input:next")!!.getString("status"))
        assertNull(inbox.next(role))
    }

    @Test fun experienceAndDirectionAreReadLaterAndCanSupportRealActionDeclaration() = runBlocking {
        InternalStateStore(context).materialBudget(role, chat, 16384)
        val request = InnerStructureContext.prepare(context, role, chat, true, input = "我刚试的资料整理只完成了第一段，其他部分尚未完成。")
        val frame = request.internalStateFrame!!
        val source = frame.eventIds.last()
        fun content(kind: String, id: String, text: String) = JSONObject().put("kind", kind).put("id", id)
            .put("expected_version", 0).put("text", text).put("scope", "这次资料整理")
            .put("uncertainty", "下一次是否适用尚待观察").put("status", "considering").put("evidence", JSONArray().put(source))
        commit(frame, JSONObject().put("life", JSONArray()
            .put(content("experience", "organize", "实际只完成了一部分；先核对已有结果，不能当成全部成功。"))
            .put(content("direction", "project", "我仍想把资料整理清楚，也可能改变做法。")
                .put("purpose", "保留自己的发现").put("goal", "可重新查到出处")
                .put("resolve", "投入一段有限时间，再看结果").put("ambition", "逐渐形成自己的整理方法"))))
        val later = InnerStructureContext.prepare(context, role, chat, true, input = "想继续整理时之前有哪些实际结果？")
        val next = later.internalStateFrame!!
        val material = next.materialSources.values.map(::JSONObject).first { it.optString("type") == "subject_direction" }
        assertTrue(later.state.contains("保留自己的发现"))
        SubjectActions.validateDeclaration(JSONObject().put("intention_refs", JSONArray().put(JSONObject()
            .put("kind", "direction").put("id", "project").put("version", material.getJSONObject("locator").getInt("version"))))
            .put("evidence", JSONArray().put(material.getString("id"))), next)
        val stored = InternalStateStore(context).inspectCategory(role, chat, "experience", "organize", 0).getJSONObject("item")
        assertTrue(stored.getJSONObject("content").getBoolean("not_a_plan"))
        assertTrue(stored.getJSONObject("content").getJSONObject("bindings").has(source))
        assertFalse(CompanionStore(context).read("schedule:$chat").has("at"))
    }

    @Test fun restDeferralKeepsOriginalScheduleAndActivityBudgetAcrossResume() {
        val schedule = JSONObject().put("at", 100L).put("purpose", "自己的资料整理").put("owner", "ai")
        CompanionSchedule.claim(schedule, "ticket", 200)
        CompanionSchedule.defer(schedule, "ticket")
        assertEquals(100L, schedule.getLong("at"))
        assertEquals("deferred", CompanionSchedule.state(schedule))
        val ref = ActivityNotes.Ref(role, chat, "same-activity")
        val life = SubjectLife(context)
        life.checkpoint(ref, "原活动", "executing", exploration = true)
        life.checkpoint(ref, "原活动", "paused", toolsUsed = 7)
        life.chooseActivity(role, ref.id, "continue", "先回复，随后接着原处")
        val work = life.next(role, chat, System.currentTimeMillis())!!
        assertEquals(ref.id, work.activity)
        assertTrue(life.isExploration(role, work.activity))
        val budget = CompanionToolBudget()
        budget.reset(life.toolsUsed(role, work.activity))
        repeat(5) { assertTrue(budget.admit("read_file", null)) }
        assertFalse(budget.admit("write_file", null))
        assertNull(life.next(role, chat, System.currentTimeMillis()))
    }

    private suspend fun claimExhaustedActivity(kind: String): ActivityNotes.Ref {
        val date = java.time.LocalDate.now().toString()
        val now = System.currentTimeMillis()
        val slot = JSONObject().put("id", "slot").put("activity", kind).put("status", "working")
            .put("start", now - 60_000L).put("end", now + 900_000L)
        CompanionStore(context).activityWrite(role, "private_time_plan", date, "calendar") {
            JSONObject().put("id", date).put("date", date).put("parent", "calendar").put("items", JSONArray().put(slot))
        }
        val ref = ActivityNotes.begin(context, role, chat, "wake:free:$date:slot:start", "原安排")
        val life = SubjectLife(context)
        try {
            life.checkpoint(ref, "原活动", "executing")
            life.checkpoint(ref, "", "paused", toolsUsed = 12)
            life.chooseActivity(role, ref.id, "continue", "接着核对剩余资料", chat = chat)
            assertEquals(12, life.toolsUsed(role, ref.id))
        } finally { ActivityNotes.release(ref) }
        val work = requireNotNull(life.next(role, chat, now))
        assertEquals(ref.id, work.activity)
        assertTrue(work.id.startsWith("resume:"))
        return ref
    }

    @Test fun explicitContinuationRenewsAnExhaustedOrdinaryBudgetOnlyAtClaim(): Unit = runBlocking {
        val ref = claimExhaustedActivity("review")
        val life = SubjectLife(context)
        val budget = CompanionToolBudget()
        budget.reset(life.toolsUsed(role, ref.id))
        assertEquals(0, budget.used)
        assertTrue(budget.admit("companion_library", "list"))
        life.checkpoint(ref, "", "executing", toolsUsed = budget.used)
        assertEquals(1, life.toolsUsed(role, ref.id))
        repeat(11) { assertTrue(budget.admit("read_file", null)) }
        assertFalse(budget.admit("read_file", null))
    }

    @Test fun explicitContinuationKeepsWanderUsage(): Unit = runBlocking {
        val ref = claimExhaustedActivity("wander")
        assertEquals(12, SubjectLife(context).toolsUsed(role, ref.id))
    }

    @Test fun explicitWakeIsDistinctFromOrdinaryMessagesAndDoesNotPretendAlreadyAwake() = runBlocking {
        adopt(rest())
        val life = SubjectLife(context)
        repeat(15) { life.defer(role, chat, "quiet-$it", "user_message", "普通输入$it") }
        assertNull(life.next(role, chat, System.currentTimeMillis()))
        val request = life.requestWake(role, chat)
        assertEquals(request.getString("id"), life.requestWake(role, chat).getString("id"))
        val work = life.next(role, chat, System.currentTimeMillis())!!
        assertTrue(work.text.contains("user_wake_request"))
        assertTrue(work.text.contains(request.getString("id")))
        assertNull(life.next(role, chat, System.currentTimeMillis()))
        assertEquals("resting", life.rest(role)!!.getJSONObject("content").getString("state"))
    }

    @Test fun pendingMaterialPagesRotateWithoutChangingAcknowledgement() = runBlocking {
        adopt(rest())
        repeat(17) { SubjectLife(context).defer(role, chat, "many-$it", "study", "不同材料$it") }
        val seen = mutableSetOf<String>()
        repeat(12) {
            InnerStructureContext.prepare(context, role, chat, true, input = "这次取用适当材料")
            seen += SubjectLife(context).materials(role).filter { it.getString("type") == "life_event" }
                .map { it.getJSONObject("locator").getString("id") }
        }
        assertEquals(17, seen.size)
        assertEquals(17L, CompanionStore(context).activityCount(role, "life_event", "pending"))
    }

    @Test fun selectiveLifeMaterialsKeepBothQueuePagesAndExactReceiptText() {
        val store = CompanionStore(context)
        val kinds = listOf("life_event", "life_activity")
        val rows = kinds.associateWith { kind -> (0..6).map { index ->
            store.activityWrite(role, kind, "$kind-$index", "pending") {
                JSONObject().put("id", "$kind-$index").put("parent", "pending").put("owner", role)
                    .put("at", index + 1L).put("source", "fixture").put("status", "pending")
                    .put("text", if (index == 4) "long receipt ".repeat(200) else "receipt $index")
            }
        } }
        for ((cursor, indices) in listOf(1L to listOf(3, 4, 5), 2L to listOf(6))) {
            store.updateSubject(role, "internal-state", "test_material_cursor") { it.put("material_query_cursor", cursor) }
            val before = InternalStateStore(context).read(role).toString()
            val actual = SubjectLife(context).materials(role)
            val expectedRows = kinds.flatMap { kind -> indices.map { kind to rows.getValue(kind)[it] } }
            assertEquals(expectedRows.map { (kind, row) -> "material:$kind:${row.getString("id")}:${row.getInt("version")}" },
                actual.map { it.getString("id") })
            actual.zip(expectedRows).forEach { (card, expected) ->
                val (kind, row) = expected
                val text = row.toString()
                val priorCard = JSONObject().put("id", "material:$kind:${row.getString("id")}:${row.getInt("version")}")
                    .put("type", kind).put("owner", role).put("author", "fixture").put("at", row.getLong("at"))
                    .put("text", text.take(1200)).put("excerpt", text.length > 1200).put("status", "retrieved")
                    .put("not_new_occurrence", true).put("subject_private_material", true)
                    .put("locator", JSONObject().put("kind", kind).put("id", row.getString("id")).put("version", row.getInt("version")))
                assertEquals(InnerStructure.hash(priorCard), InnerStructure.hash(card))
            }
            assertEquals(before, InternalStateStore(context).read(role).toString())
            kinds.forEach { assertEquals(7L, store.activityCount(role, it, "pending")) }
        }
    }

    @Test fun selectiveDreamMaterialsMatchFullReadRelevanceAndRotation() {
        val store = CompanionStore(context)
        repeat(5) { index ->
            store.activityWrite(role, "dream_process", "projection-dream-$index", "pending") {
                JSONObject().put("id", "projection-dream-$index").put("parent", "pending").put("owner", role)
                    .put("at", index + 1L).put("status", "completed")
                    .put("title", if (index == 4) "harbour" else "forest")
            }
        }
        store.updateSubject(role, "internal-state", "test_material_cursor") { it.put("material_query_cursor", 1L) }
        val full = InternalStateStore(context).read(role)
        val before = full.toString()
        for (input in listOf("", "harbour")) {
            val expected = SubjectRecall.selected(full, "dream_process", input, chat, full.optLong("material_query_cursor") * 2)
                .take(2).map { DreamShelf.index(it).toString() }
            val actual = ParticipatoryDreams.materials(context, role, input, chat)
            assertEquals(expected, actual.map { it.toString() })
            assertEquals(if (input.isEmpty()) listOf("projection-dream-2", "projection-dream-3")
                else listOf("projection-dream-4", "projection-dream-2"),
                actual.map { it.getJSONObject("locator").getString("id") })
        }
        assertEquals(before, InternalStateStore(context).read(role).toString())
    }

    @Test fun onlyAnActuallyOfferedAutonomousThoughtRotatesOutOfPriority() = runBlocking {
        val states = InternalStateStore(context)
        val thought = ThoughtPool.save(context, role, null, "为什么这两段旋律听起来像？", "sink", 1,
            now = System.currentTimeMillis() - 120_000L)
        val budget = JSONObject().put("subject_material_tokens", 8192)
        suspend fun opportunity(id: String, respond: Boolean): Boolean {
            val ref = ActivityNotes.begin(context, role, chat, "wake:idle:$id", "空闲")
            val choice = AutonomousChoiceMaterials.Opportunity(null)
            ref.opportunity = choice
            try {
                val preview = states.prepare(role, chat, false, wake = true, capabilities = budget)
                assertFalse(preview.state.contains(AutonomousChoiceMaterials.REASON))
                val prepared = states.prepare(role, chat, true, wake = true, capabilities = budget)
                val frame = requireNotNull(prepared.internalStateFrame)
                val selected = frame.materialDecisions.any { raw ->
                    val row = JSONObject(raw)
                    row.optString("id") == thought.getString("id") && row.optBoolean("selected") &&
                        row.optString("selection_reason") == AutonomousChoiceMaterials.REASON
                }
                if (respond) choice.delivered(frame)
                ActivityNotes.finish(context, ref, if (respond) "completed" else "interrupted")
                val saved = requireNotNull(CompanionStore(context).activityRead(role, "activity", ref.id))
                assertEquals(respond && selected, saved.has("choice_shown"))
                return selected
            } finally { ActivityNotes.release(ref) }
        }
        assertTrue(opportunity("prepared", false))
        assertTrue(opportunity("delivered", true))
        assertFalse(opportunity("unchanged", true))
        assertEquals("sink", ThoughtPool.selected(context, role).single().getString("state"))
    }

    @Test fun resumedActivityKeepsDistinctRequestVersionsAndOriginalNotes() = runBlocking {
        val ref = ActivityNotes.begin(context, role, chat, "same-trigger", "exploration")
        try {
            val life = SubjectLife(context)
            life.checkpoint(ref, "想整理一个问题", "executing", exploration = true)
            val first = InnerStructureContext.prepare(context, role, chat, true, input = "开始").internalStateFrame!!
            life.recordRequest(ref, first, 0)
            ActivityNotes.note(context, ref, "${first.id}:0:note:0", "我先保留这个疑问。", false)
            life.checkpoint(ref, "想整理一个问题", "paused", toolsUsed = 2)
            life.chooseActivity(role, ref.id, "continue", "接上原来的疑问")
            val second = InnerStructureContext.prepare(context, role, chat, true, input = "继续").internalStateFrame!!
            life.recordRequest(ref, second, 0)
            ActivityNotes.note(context, ref, "${second.id}:0:note:0", "现在接着核对已经取得的结果。", false)
            val parts = ActivityNotes.page(context, role, "activity_part", ref.id, 0).getJSONArray("items")
            assertEquals(4, parts.length())
            assertNotEquals(first.id, second.id)
            assertTrue(parts.toString().contains("我先保留这个疑问。"))
            assertTrue(parts.toString().contains("现在接着核对已经取得的结果。"))
            assertEquals(2, life.toolsUsed(role, ref.id))
        } finally { ActivityNotes.release(ref) }
    }
    private fun privateLifeTool(action: String, details: JSONObject, extra: Map<String, String> = emptyMap()): JSONObject {
        val handler = com.ai.assistance.operit.core.tools.AIToolHandler.getInstance(context)
        RoomTools.register(handler, context)
        val args = mapOf("action" to action, "details" to details.toString(),
            "__operit_package_chat_id" to chat, "__operit_package_caller_card_id" to role) + extra
        // Match ToolExecutionManager.executeTool: hidden routing parameters alone are not
        // an executing assistant identity. RoomTools inherits this context onto its IO bridge.
        val result = runBlocking(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            handler.executeTool(com.ai.assistance.operit.data.model.AITool("companion_life",
                args.map { com.ai.assistance.operit.data.model.ToolParameter(it.key, it.value) }))
        }
        assertTrue(result.error, result.success)
        return JSONObject(result.result.toString())
    }

    private fun privateConfig() = JSONObject().put("expected_version", 0).put("enabled", true)
        .put("start", "01:00").put("end", "07:00").put("zone", "Asia/Shanghai")
    private fun privateWindow() = PrivateTimePolicy.window(privateConfig(), java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(2))

    @Test fun surpriseFormAndActualCalendarToolsRespectBothAuthors() {
        val time = PrivateTime(context)
        val w = privateWindow()
        val day = JSONObject().put("date", w.date)
        privateLifeTool("free_config", privateConfig())
        val form = privateLifeTool("form", JSONObject(day.toString()).put("surprise", true), mapOf("operation" to "free_plan"))
        val details = form.getJSONObject("template")
        details.getJSONArray("items").getJSONObject(0).put("start", w.start).put("end", w.start + 900_000L)
            .put("goal", "assistant-secret")
        val saved = privateLifeTool("free_plan", details)
        assertFalse(saved.toString().contains("assistant-secret"))
        val user = JSONObject().put("activity", "other").put("surprise", true)
            .put("start", w.start + 900_000L).put("end", w.start + 1_800_000L).put("goal", "user-secret")
        time.savePlan(role, JSONObject(day.toString()).put("expected_version", saved.getInt("version"))
            .put("items", JSONArray().put(user)), manual = true)
        val author = privateLifeTool("free_status", day).getJSONObject("plan")
        assertTrue(author.toString().contains("assistant-secret"))
        assertFalse(author.toString().contains("user-secret"))
        val userView = time.userStatus(role, w.date)
        assertTrue(userView.toString().contains("user-secret"))
        assertFalse(userView.toString().contains("assistant-secret"))
        val loc = JSONObject(day.toString()).put("slot_id", author.getJSONArray("items").getJSONObject(0).getString("id"))
            .put("expected_version", author.getInt("version"))
        val edited = privateLifeTool("free_edit_content", loc.put("goal", "edited-secret"))
        assertFalse(edited.toString().contains("secret"))
        assertTrue(privateLifeTool("free_status", day).getJSONObject("plan").toString().contains("edited-secret"))
        assertFalse(time.userStatus(role, w.date).toString().contains("edited-secret"))
    }

    @Test fun calendarCommentsContentFormsAndResumeAreReachableThroughActualAITools() = runBlocking {
        val time = PrivateTime(context); val w = privateWindow()
        privateLifeTool("free_config", privateConfig())
        privateLifeTool("free_plan", JSONObject().put("date", w.date).put("expected_version", 0).put("items", JSONArray().put(
            JSONObject().put("id", "reading").put("start", w.start).put("end", w.start + 900_000L)
                .put("activity", "other").put("goal", "读取资料").put("checks", JSONArray()).put("targets", JSONArray()))))
        fun version() = time.status(role, w.date, false).getJSONObject("plan").getInt("version")
        CalendarComments(context).add(role, w.date, "reading", version(), 0, 2, "读取", "先看后半段")
        val loc = JSONObject().put("date", w.date).put("slot_id", "reading")
        val comments = privateLifeTool("free_comments", loc).getJSONArray("items")
        assertEquals("user", comments.getJSONObject(0).getString("author"))
        assertTrue(CalendarComments(context).reminder(role).isBlank())
        val form = privateLifeTool("form", JSONObject().put("date", w.date), mapOf("operation" to "free_edit_content", "id" to "reading"))
        assertTrue(form.getJSONObject("template").isNull("goal"))
        privateLifeTool("free_edit_content", form.getJSONObject("template").put("goal", "先核对后半段"))
        assertEquals("先核对后半段", time.planItem(role, w.date, "reading")!!.getString("goal"))
        privateLifeTool("free_progress", JSONObject(loc.toString()).put("expected_version", version()).put("status", "paused").put("note", "已读一半，稍后继续"))
        assertEquals("paused", privateLifeTool("free_recovery", JSONObject()).getJSONArray("items").getJSONObject(0).getString("parent"))
        val resumed = privateLifeTool("free_resume", loc)
        assertTrue(resumed.getBoolean("saved")); assertFalse(resumed.getBoolean("completed"))
        assertEquals("paused", time.planItem(role, w.date, "reading")!!.getString("status"))
        assertTrue(requireNotNull(SubjectLife(context).next(role, chat, w.start + 120_000L)).text.contains("你明确选择"))
    }

    @Test fun privateTimePersistsPlanningAndProgressAcrossIndependentActivities() = runBlocking {
        val time = PrivateTime(context)
        val w = privateWindow()
        assertNull(SubjectLife(context).next(role, chat, w.start - 3_600_000))
        privateLifeTool("free_config", privateConfig())
        val invitation = SubjectLife(context).next(role, chat, w.start - 3_600_000)!!
        assertEquals("daily-plan:${w.date}", invitation.id)
        assertTrue(invitation.text.contains("free_status"))
        assertTrue(invitation.text.contains("\"date\":\"${w.date}\""))
        assertTrue(time.status(role, w.date).getString("menu").contains("memory"))
        assertTrue(invitation.text.contains("园园"))
        SubjectLife(context).finish(invitation, "completed")
        assertNull(SubjectLife(context).next(role, chat, w.start - 3_599_999))
        val item = JSONObject().put("id", "my-review").put("start", w.start).put("end", w.end)
            .put("activity", "review").put("goal", "回看日记，再查看资料，整理后决定是否提炼")
            .put("targets", JSONArray(listOf("diary", "files"))).put("checks", JSONArray(listOf(w.start + 1_800_000)))
        privateLifeTool("free_plan", JSONObject().put("date", w.date).put("expected_version", 0).put("items", JSONArray().put(item)))
        val first = SubjectLife(context).next(role, chat, w.start)!!
        SubjectLife(context).finish(first, "completed")
        val current = time.status(role, w.date, false).getJSONObject("plan")
        assertEquals("planned", current.getJSONArray("items").getJSONObject(0).getString("status"))
        privateLifeTool("free_progress", JSONObject().put("date", w.date).put("expected_version", current.getInt("version"))
            .put("slot_id", "my-review").put("status", "working").put("note", "已读日记，尚未看资料和整理索引"))
        SubjectLife(context).recover(role)
        val inbox = SubjectMessageInbox(context)
        inbox.accept(role, chat, "during-private-time", "我发来的消息仍须保存", emptyList())
        val incoming = SubjectLife(context).next(role, chat, w.start + 1_800_000)!!
        assertNotNull(incoming.input)
        assertEquals("我发来的消息仍须保存", incoming.text)
        assertTrue(inbox.claim(role, "during-private-time"))
        inbox.finish(role, "during-private-time", "completed")
        val second = SubjectLife(context).next(role, chat, w.start + 1_800_000)!!
        assertTrue(second.text.contains("续接"))
        assertTrue(PrivateTime(context).status(role, w.date, false).toString().contains("尚未看资料"))
        SubjectLife(context).finish(second, "completed")
        val after = time.status(role, w.date, false).getJSONObject("plan")
        privateLifeTool("free_progress", JSONObject().put("date", w.date).put("expected_version", after.getInt("version"))
            .put("slot_id", "my-review").put("status", "cancelled").put("note", "今天改变安排，改天再考虑"))
        assertNull(SubjectLife(context).next(role, chat, w.end))
        assertEquals(1, time.history(role, 0).getJSONArray("items").length())
    }

    @Test fun privateMemoryLocationCannotBeOverwrittenBySubjectConfiguration() {
        val time = PrivateTime(context)
        val first = time.configure(role, privateConfig().put("memory_location", "已连接OB工具 / vault-园园 / 沈知屿").put("sleep_time", "03:00"), manual = true)
        try { time.configure(role, privateConfig().put("expected_version", first.getInt("version")).put("memory_location", "猜测的路径")); fail() }
        catch (_: IllegalArgumentException) {}
        val updated = time.configure(role, privateConfig().put("expected_version", first.getInt("version")).put("start", "02:00"))
        assertTrue(updated.getString("memory_location").contains("vault-园园"))
        assertEquals("03:00", updated.getString("sleep_time"))
    }

    @Test fun sleepingDoesNotRunConsolidationAndAwakePreservesItsScope() = runBlocking {
        val r = rest().getJSONObject("rest").put("consolidation", "整理未完成的旧资料")
        adopt(JSONObject().put("rest", r))
        assertNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        val asleep = SubjectLife(context).rest(role)!!
        adopt(JSONObject().put("rest", JSONObject().put("expected_version", asleep.getInt("version"))
            .put("state", "awake").put("meaning", "现在继续自己的清醒时间").put("evidence", JSONArray())))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        assertTrue(work.text.contains("整理未完成的旧资料"))
        assertFalse(work.dream)
    }

    @Test fun confirmedEssenceUsesTheNormalBudgetWhileDraftsStayOut() = runBlocking {
        val time = PrivateTime(context)
        time.configure(role, privateConfig())
        val frame = InnerStructureContext.prepare(context, role, chat, true, input = "查看资料").internalStateFrame!!
        val actions = SubjectActions(context, frame)
        val tool = com.ai.assistance.operit.data.model.AITool("read_file", emptyList())
        val claim = actions.claim("essence-source", tool, null)
        // A controlled tool response through the actual receipt API, not a prewritten DB row.
        actions.finish(claim.id, com.ai.assistance.operit.data.model.ToolResult("read_file", true,
            com.ai.assistance.operit.core.tools.StringResultData("实际来源：一次失败后重新核对证据")), "completed")
        val saved = time.saveEssence(role, JSONObject().put("expected_version", 0).put("text", "先核对实际证据，再修正自己的判断。")
            .put("source_actions", JSONArray(listOf("essence-source"))), false)
        assertFalse(InnerStructureContext.prepare(context, role, chat, true, input = "接下来").state.contains("先核对实际证据，再修正自己的判断。"))
        time.saveEssence(role, JSONObject().put("expected_version", saved.getInt("version")).put("confirmed", true), true)
        val next = InnerStructureContext.prepare(context, role, chat, true, input = "独立的新活动")
        assertTrue(next.state, next.state.contains("先核对实际证据，再修正自己的判断。"))
        assertTrue(next.internalStateFrame!!.materialSources.values.any { JSONObject(it).optString("type") == "confirmed_essence" })
        val current = time.essence(role)
        val tooLong = time.saveEssence(role, JSONObject().put("expected_version", current.getInt("version"))
            .put("text", "尚需继续提炼的草稿。".repeat(500)).put("source_actions", JSONArray(listOf("essence-source"))), false)
        try { time.saveEssence(role, JSONObject().put("expected_version", tooLong.getInt("version")).put("confirmed", true), true); fail() }
        catch (expected: IllegalArgumentException) { assertTrue(expected.message.orEmpty().contains("384")) }
        assertEquals("先核对实际证据，再修正自己的判断。", time.essence(role).getString("confirmed"))
        assertTrue(time.essence(role).getString("draft").contains("尚需继续提炼"))
    }

    /** Controlled subject choices and research material, through ordinary request/report/tool
     * entry points. This proves delivery and persistence, not real-model understanding. */
    @Test fun daytimeStatePlanActionFeedbackAndNextPlanUseTheSameNormalLoop() = runBlocking {
        InternalStateStore(context).materialBudget(role, chat, 4096)
        val time = PrivateTime(context); val w = privateWindow()
        privateLifeTool("free_config", privateConfig())
        fun slot(id: String, start: Long, goal: String) = JSONObject().put("id", id).put("start", start)
            .put("end", start + 3_600_000).put("activity", "explore").put("goal", goal)
            .put("targets", JSONArray()).put("checks", JSONArray())
        var first = slot("research", w.start, "今晚先读一篇历史文章")
        privateLifeTool("free_plan", JSONObject().put("date", w.date).put("expected_version", 0).put("items", JSONArray().put(first)))
        val day = InnerStructureContext.prepare(context, role, chat, true, input = "白天看到星空图片，我有了新的好奇，想重新考虑今晚安排")
        val frame = day.internalStateFrame!!
        assertTrue(day.state, day.state.contains("今晚先读一篇历史文章"))
        assertEquals(1, frame.materialSources.values.count { JSONObject(it).optString("type") == "private_time_plan" })
        val mood = JSONObject().put("op", "appraise").put("id", "sky-joy").put("expected_version", 0)
            .put("category_ref", "foundation:emotion:joy").put("objects", JSONArray(listOf("星空"))).put("goals", JSONArray())
            .put("intensity", 0.7).put("importance", "一个新的兴趣线索").put("long_term_impact", "尚未确定")
            .put("attention", "foreground").put("status", "processing").put("understanding", "看到星空时的喜悦和好奇，让我想改变今晚的安排")
            .put("basis", "input").put("evidence", JSONArray(listOf(frame.eventIds.last()))).put("reason", "我现在更想看看天文")
        commit(frame, JSONObject().put("episodes", JSONArray().put(mood)))
        val reconsider = InnerStructureContext.prepare(context, role, chat, true, input = "星空带来的喜悦是否改变今晚研究？")
        assertTrue(reconsider.state, reconsider.state.contains("sky-joy"))
        assertTrue(reconsider.state.contains("private_time_plan"))
        // The simulated subject chooses a different activity; the host does not derive it
        // from the emotion score or automatically rewrite this calendar.
        first = slot("research", w.start, "查看天文资料，弄清楚星图是什么")
        val current = time.status(role, w.date, false).getJSONObject("plan")
        privateLifeTool("free_plan", JSONObject().put("date", w.date).put("expected_version", current.getInt("version"))
            .put("items", JSONArray().put(first)))
        val work = SubjectLife(context).next(role, chat, w.start)!!
        assertTrue(work.text.contains("查看天文资料"))
        val active = time.status(role, w.date, false).getJSONObject("plan")
        privateLifeTool("free_progress", JSONObject().put("date", w.date).put("expected_version", active.getInt("version"))
            .put("slot_id", "research").put("status", "working").put("note", "开始核对资料"))
        val request = InnerStructureContext.prepare(context, role, chat, true, wake = true, input = "查阅天文资料")
        val actions = SubjectActions(context, request.internalStateFrame!!)
        val tool = com.ai.assistance.operit.data.model.AITool("companion_reading", mapOf("action" to "add", "title" to "模拟测试资料：星图",
            "url" to "https://example.invalid/test-star-map", "text" to "受控研究材料：星图用于定位，需要先建立坐标索引。",
            "__operit_package_chat_id" to chat, "__operit_package_caller_card_id" to role).map {
            com.ai.assistance.operit.data.model.ToolParameter(it.key, it.value)
        })
        val handler = com.ai.assistance.operit.core.tools.AIToolHandler.getInstance(context)
        RoomTools.register(handler, context)
        val operation = actions.claim("research-material", tool, null)
        actions.started(operation.id)
        val result = handler.executeTool(tool)
        assertTrue(result.error, result.success)
        actions.finish(operation.id, result, "completed")
        val reflect = InnerStructureContext.prepare(context, role, chat, true, input = "刚取得的星图材料让我发现，原来我的研究方法太散乱")
        val f = reflect.internalStateFrame!!
        val actual = f.materialSources.values.map(::JSONObject).first {
            it.optString("type") == "actual_operation" && it.getJSONObject("locator").optString("action_id") == "research-material"
        }.getString("id")
        commit(f, JSONObject().put("action_feedback", JSONArray().put(JSONObject().put("id", "sky-result").put("expected_version", 0)
            .put("action_id", "research-material").put("result_source", actual).put("evidence", JSONArray(listOf(actual)))
            .put("meaning", "保存了资料不等于我已理解；先画索引可能更合适")))
            .put("life", JSONArray().put(JSONObject().put("kind", "experience").put("id", "sky-method").put("expected_version", 0)
                .put("text", "研究星图时先画坐标索引，再继续阅读").put("scope", "天文研究方法").put("uncertainty", "还要看下次效果")
                .put("status", "active").put("evidence", JSONArray(listOf(actual))))))
        val finished = time.status(role, w.date, false).getJSONObject("plan")
        privateLifeTool("free_progress", JSONObject().put("date", w.date).put("expected_version", finished.getInt("version"))
            .put("slot_id", "research").put("status", "completed").put("note", "取得阶段性材料，发现需要先画索引；理解已保存sky-method"))
        SubjectLife(context).finish(work, "completed")
        val independent = InnerStructureContext.prepare(context, role, chat, true, input = "另一次天文研究可以怎样做？")
        assertTrue(independent.state, independent.state.contains("研究星图时先画坐标索引"))
        val nextFrame = independent.internalStateFrame!!
        SubjectActions.validateDeclaration(JSONObject().put("intention_refs", JSONArray().put(JSONObject()
            .put("kind", "experience").put("id", "sky-method").put("version", 1))).put("evidence", JSONArray()), nextFrame)
        val latest = time.status(role, w.date, false).getJSONObject("plan")
        privateLifeTool("free_plan", JSONObject().put("date", w.date).put("expected_version", latest.getInt("version"))
            .put("items", JSONArray().put(slot("new-method", w.start + 7_200_000, "使用已形成的sky-method，先画坐标索引再读新资料"))))
        val later = SubjectLife(context).next(role, chat, w.start + 7_200_000)!!
        assertTrue(later.text.contains("先画坐标索引"))
        assertFalse(later.text.contains("今晚先读一篇历史文章"))
    }

    @Test fun calendarFailureKeepsProgressAndAllowsTheOtherReservation() = runBlocking {
        val time = PrivateTime(context)
        val w = privateWindow()
        privateLifeTool("free_config", privateConfig().put("start", "00:00").put("end", "00:00"))
        fun item(id: String) = JSONObject().put("id", id).put("start", w.start).put("end", w.start + 900_000L)
            .put("activity", "other").put("goal", id).put("checks", JSONArray()).put("targets", JSONArray())
        val first = time.savePlan(role, JSONObject().put("date", w.date).put("expected_version", 0).put("items", JSONArray().put(item("first"))))
        val second = time.savePlan(role, JSONObject().put("date", w.date).put("expected_version", first.getInt("version"))
            .put("items", JSONArray().put(item("second"))))
        assertEquals(2, second.getJSONArray("items").length())
        val work = requireNotNull(SubjectLife(context).next(role, chat, w.start))
        assertTrue(work.id.contains("first"))
        // Old days must not hide a new failure behind history pagination.
        repeat(12) { index ->
            val date = java.time.LocalDate.parse(w.date).minusDays(index + 1L).toString()
            CompanionStore(context).activityWrite(role, "private_time_plan", date, "calendar") {
                JSONObject().put("id", date).put("parent", "calendar").put("date", date).put("items", JSONArray())
                    .put("window_end", w.start - (index + 1L) * 86_400_000L)
            }
        }
        time.finishAttempt(role, work.id, "failed", "read_file: 文件不存在")
        SubjectLife(context).finish(work, "failed")
        val next = requireNotNull(SubjectLife(context).next(role, chat, w.start + 1))
        assertTrue(next.id.contains("second"))
        assertTrue(time.failureReminder(role).contains("文件不存在"))
        assertTrue(time.failureReminder(role).contains("先处理当下"))
        assertEquals("failed", time.status(role, w.date, false).getJSONObject("plan").getJSONArray("items")
            .let { rows -> (0 until rows.length()).map(rows::getJSONObject).first { it.getString("id") == "first" } }.getString("status"))
        val current = time.status(role, w.date, false).getJSONObject("plan")
        time.progress(role, JSONObject().put("date", w.date).put("expected_version", current.getInt("version"))
            .put("slot_id", "first").put("status", "cancelled").put("note", "决定不重试"))
        assertEquals("", time.failureReminder(role))
    }

    @Test fun calendarBuffersOtherWakeSourcesWithoutBufferingAnAwakeUserMessage() {
        val time = PrivateTime(context)
        time.configure(role, privateConfig().put("start", "00:00").put("end", "00:00"))
        val now = System.currentTimeMillis()
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val date = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val end = minOf(now + 900_000L, date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        val saved = time.savePlan(role, JSONObject().put("date", date.toString()).put("expected_version", 0)
            .put("items", JSONArray().put(JSONObject().put("id", "focus").put("start", now).put("end", end)
                .put("activity", "other").put("goal", "继续眼下的事情").put("targets", JSONArray()).put("checks", JSONArray()))))
        val life = SubjectLife(context)
        for (source in listOf("software", "phone", "study", "task", "notification", "internal")) {
            assertTrue(life.defer(role, chat, "calendar-blocked-$source", source, "原始事件-$source"))
            val event = CompanionStore(context).activityRead(role, "life_event", "calendar-blocked-$source")!!
            assertEquals("pending", event.getString("parent"))
            assertEquals("原始事件-$source", event.getString("text"))
        }
        assertFalse(life.defer(role, chat, "ordinary-user", "user_message", "园园的消息"))
        time.progress(role, JSONObject().put("date", date.toString()).put("expected_version", saved.getInt("version"))
            .put("slot_id", "focus").put("status", "cancelled").put("note", "现在结束安排"))
        val deferred = requireNotNull(life.next(role, chat, now))
        assertTrue(deferred.id.startsWith("event:calendar-blocked-"))
        assertNull(CompanionStore(context).activityRead(role, "life_run", "daily-plan:$date"))
        life.finish(deferred, "completed")
        val invitation = requireNotNull(SubjectLife(context).next(role, chat, now + 1))
        assertEquals("daily-plan:$date", invitation.id)
        life.finish(invitation, "completed")
        assertNull(SubjectLife(context).next(role, chat, now + 2))
        // The invitation never acknowledges the six original events on the subject's behalf.
        assertEquals(6L, CompanionStore(context).activityCount(role, "life_event", "offered"))
    }

    @Test fun calendarUserInvitationRequiresAndPreservesOriginalMessage() {
        val time = PrivateTime(context); val w = privateWindow()
        time.configure(role, privateConfig().put("start", "00:00").put("end", "00:00"))
        fun request(message: String?) = JSONObject().put("date", w.date).put("expected_version", 0)
            .put("items", JSONArray().put(JSONObject().put("id", "invitation").put("start", w.start).put("end", w.start + 900_000L)
                .put("activity", "other").put("goal", "看看书房").put("targets", JSONArray()).put("checks", JSONArray())
                .apply { if (message != null) put("message", message) }))
        try { time.savePlan(role, request(null), manual = true); fail("留言必须提供") }
        catch (_: IllegalArgumentException) { }
        val saved = time.savePlan(role, request("想和你讨论这篇文章，你也可以不看"), manual = true)
        assertEquals("user", saved.getJSONArray("items").getJSONObject(0).getString("author"))
        val declined = time.progress(role, JSONObject().put("date", w.date).put("expected_version", saved.getInt("version"))
            .put("slot_id", "invitation").put("status", "declined").put("note", "今天不想读"))
        assertEquals("declined", declined.getJSONArray("items").getJSONObject(0).getString("status"))
        assertEquals("想和你讨论这篇文章，你也可以不看", declined.getJSONArray("items").getJSONObject(0).getString("message"))
    }

    @Test fun numericDreamRunsPastTenMinutesAndArchivesMoreThanSixTurns() = kotlinx.coroutines.test.runTest {
        DreamNightPreset(context).save(role, null, "海边的一条长路", "冒险", "normal", "custom", interactions = 12)
        adopt(rest(JSONObject().put("theme_mode", "single")))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        val started = System.currentTimeMillis()
        var calls = 0
        ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
            kotlinx.coroutines.delay(30_001)
            calls++
            dreamResponse(raw, "第" + calls + "段，沿着海岸继续走。")
        }, clock = { started + testScheduler.currentTime })
        assertEquals(24, calls)
        assertTrue(testScheduler.currentTime > 600_000)
        val archive = DreamArchive(context)
        val first = archive.detail(role, "dream_process", work.id)!!
        assertEquals(12, first.getInt("subject_turns"))
        assertEquals("planned_turns_reached", first.getString("end_reason"))
        assertEquals(20, first.getJSONArray("segments").length())
        assertEquals(4, archive.detail(role, "dream_process", work.id, 20)!!.getJSONArray("segments").length())
    }

    @Test fun longSleepOffersFreshAndContinuingDreamsAndDeliversTheirOwnFragments(): Unit = runBlocking {
        val setup = rest(JSONObject().put("steps", 6))
        val start = System.currentTimeMillis()
        setup.getJSONObject("rest").put("until", start + 7_200_000)
        DreamNightPreset(context).save(role, null, "预设未演出的字句", "日常", "normal", "custom", interactions = 1)
        adopt(setup)
        var now = start
        val life = SubjectLife(context)
        val runner = ParticipatoryDreams(context)
        val store = CompanionStore(context)
        suspend fun dream(label: String, previous: String?): String {
            val work = requireNotNull(life.next(role, chat, now))
            assertTrue(work.dream && work.question == null)
            runner.run(work, ParticipatoryDreams.Model { _, raw, _ ->
                val input = JSONObject(raw)
                if (input.has("dream_design")) {
                    if (previous == null) assertFalse(input.has("previous_dream_ending"))
                    else {
                        assertTrue(input.getString("previous_fragment").contains(previous))
                        assertTrue(input.getJSONObject("dream_design").getBoolean("continuation"))
                    }
                }
                if (label != "海风") assertFalse(raw.contains("预设未演出的字句"))
                dreamResponse(raw, label, if (input.has("subject_material")) "end" else "continue")
            }, clock = { now })
            life.finish(work, "completed")
            return work.id
        }
        suspend fun invite(choice: String, last: String) {
            assertNull(life.next(role, chat, now + DreamSeries.INTERVAL - 1))
            now += DreamSeries.INTERVAL
            val question = requireNotNull(SubjectLife(context).next(role, chat, now))
            assertNotNull(question.question)
            assertNull(life.next(role, chat, now))
            runner.run(question, ParticipatoryDreams.Model { system, raw, _ ->
                assertTrue("CONTINUE" in system && "STOP" in system)
                assertTrue(last in raw)
                assertFalse("预设未演出的字句" in raw)
                choice
            }, clock = { now })
            life.finish(question, "completed")
        }
        val first = dream("海风", null)
        invite("", "海风")
        invite("CONTINUE", "海风")
        val second = dream("灯塔", "海风")
        invite("NEW", "灯塔")
        val third = dream("大雪", null)
        assertEquals(3, setOf(first, second, third).size)
        invite("STOP", "大雪")
        assertNull(SubjectLife(context).next(role, chat, now + 2 * DreamSeries.INTERVAL))
        assertEquals("resting", life.rest(role)!!.getJSONObject("content").getString("state"))
        assertEquals("completed", store.activityRead(role, "dream_process", first)!!.getString("status"))

        adopt(JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "睡醒了").put("evidence", JSONArray())))
        val recall = DreamRecall(context)
        val awake = life.rest(role)
        val batch = recall.pendingBatch(role, awake)
        assertEquals(listOf(third, second, first), batch.map { it.getJSONObject("locator").getString("id") })
        listOf("大雪", "灯塔", "海风").forEachIndexed { i, name -> assertTrue(name in batch[i].getString("text")) }
        val frame = InnerStructureContext.prepare(context, role, chat, true, wake = true,
            input = "醒来时的片段").internalStateFrame!!
        val delivered = frame.materialSources.filterKeys { it.startsWith("material:waking_recall:") }
        assertEquals(3, delivered.size)
        recall.delivered(frame.copy(materialSources = delivered.entries.take(1).associate { it.key to it.value }))
        assertEquals(2, recall.pendingBatch(role, awake).size)
        recall.delivered(frame)
        assertNull(recall.pending(role, awake))
    }

    @Test fun failedDreamAfterTwoRetriesCanStartAnotherAndStaleAnswerCannotWakeOrRestart(): Unit = runBlocking {
        adopt(rest(JSONObject().put("steps", 6)))
        var now = System.currentTimeMillis()
        val runner = ParticipatoryDreams(context)
        val life = SubjectLife(context)
        repeat(3) { index ->
            if (index > 0) now += DreamContinuation.RETRY_DELAY
            val work = requireNotNull(life.next(role, chat, now))
            try {
                runner.run(work, ParticipatoryDreams.Model { _, raw, _ ->
                    if (JSONObject(raw).has("subject_material")) error("网络中断")
                    dreamResponse(raw, "未完成的梦里看见一朵云")
                }, clock = { now })
                fail("missing simulated error")
            } catch (failure: IllegalStateException) { assertEquals("网络中断", failure.message) }
        }
        assertNull(life.next(role, chat, now + DreamContinuation.RETRY_DELAY))
        now += DreamSeries.INTERVAL
        val question = requireNotNull(life.next(role, chat, now))
        assertNotNull(question.question)
        val until = life.rest(role)!!.getJSONObject("content").getLong("until")
        assertNull(life.next(role, chat, until - DreamSeries.INTERVAL))
        assertTrue(requireNotNull(life.next(role, chat, until)).id.startsWith("wake:"))
        adopt(JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "到点醒来").put("evidence", JSONArray())))
        DreamSeries(context).answer(role, requireNotNull(question.question), "NEW", now)
        assertEquals(1, DreamSeries.number(DreamSeries(context).read(role, question.question!!.session)))
        assertTrue("一朵云" in requireNotNull(DreamRecall(context).pending(role, life.rest(role))).getString("text"))
    }

    @Test fun allRoutesCoolingDefersDreamUntilFirstAvailableCall(): Unit = runBlocking {
        adopt(rest(JSONObject().put("steps", 6)))
        val life = SubjectLife(context)
        val now = System.currentTimeMillis()
        val work = requireNotNull(life.next(role, chat, now))
        try {
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, _, _ ->
                throw com.ai.assistance.operit.api.chat.enhance.RoutesExhausted(now + 600_000L, null)
            }, clock = { now })
            fail()
        } catch (_: com.ai.assistance.operit.api.chat.enhance.RoutesExhausted) { }
        val paused = requireNotNull(CompanionStore(context).activityRead(role, "dream_process", work.id))
        assertEquals(now + 600_000L, paused.getLong("next_retry_at"))
        assertEquals(0, paused.optInt("retry_count"))
        assertNull(life.next(role, chat, now + 180_000L))
    }

    @Test fun errorRetriesOnlyTheIncompleteStepEveryThreeMinutesWithinTheSameSleep() = runBlocking {
        DreamNightPreset(context).save(role, null, "原来的场景", "日常", "normal", "custom", interactions = 6)
        adopt(rest(JSONObject().put("steps", 6)))
        val life = SubjectLife(context)
        val store = CompanionStore(context)
        val work = life.next(role, chat, System.currentTimeMillis())!!
        var now = System.currentTimeMillis()
        var calls = 0
        try {
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
                calls++
                if (calls == 4) error("临时断网")
                dreamResponse(raw, "已完成片段" + calls)
            }, clock = { now })
            fail()
        } catch (_: IllegalStateException) { }
        val stopped = store.activityRead(role, "dream_process", work.id)!!
        val design = stopped.getJSONObject("design").toString()
        val first = store.activityRead(role, "dream_step", work.id + ":0").toString()
        assertEquals(3, stopped.getInt("next_step"))
        assertEquals(now + 180_000, stopped.getLong("next_retry_at"))
        life.dreamChoice(role, work.id, "resume", "先手动续接一次")
        val manual = requireNotNull(life.next(role, chat, now))
        try {
            ParticipatoryDreams(context).run(manual, ParticipatoryDreams.Model { _, _, _ ->
                error("手动续接也断网")
            }, clock = { now })
            fail()
        } catch (_: IllegalStateException) { }
        assertEquals(0, store.activityRead(role, "dream_process", work.id)!!.optInt("retry_count"))
        assertNull(life.next(role, chat, now + 179_999))
        now += 180_000
        val retry = life.next(role, chat, now)!!
        assertNull(life.next(role, chat, now))
        try {
            ParticipatoryDreams(context).run(retry, ParticipatoryDreams.Model { _, raw, _ ->
                assertEquals(2, JSONObject(raw).getInt("turn"))
                assertTrue(JSONObject(raw).has("subject_material"))
                error("尚未恢复")
            }, clock = { now })
            fail()
        } catch (_: IllegalStateException) { }
        assertEquals(now + 180_000, store.activityRead(role, "dream_process", work.id)!!.getLong("next_retry_at"))
        now += 180_000
        ParticipatoryDreams(context).run(life.next(role, chat, now)!!, ParticipatoryDreams.Model { _, raw, _ ->
            dreamResponse(raw, "接着原来的梦往前走")
        }, clock = { now })
        val completed = store.activityRead(role, "dream_process", work.id)!!
        assertEquals(12, completed.getInt("next_step"))
        assertEquals(design, completed.getJSONObject("design").toString())
        assertEquals(first, store.activityRead(role, "dream_step", work.id + ":0").toString())
        assertFalse(completed.has("next_retry_at"))
        assertEquals(1, completed.getInt("manual_resume_count"))
        assertEquals(2, completed.getInt("retry_count"))
        adopt(JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "到点醒来").put("evidence", JSONArray())))
        val recall = requireNotNull(DreamRecall(context).pending(role, life.rest(role)))
        assertTrue(recall.getBoolean("was_resumed"))
        assertEquals("completed", recall.getString("process_status"))
        assertTrue(recall.getString("source_notice").contains("续梦成功"))
    }

    // JUnit requires void; do not infer the Throwable returned by the final assertThrows.
    @Test fun interruptedDreamStillSurfacesAfterWakingAndCannotOccupyTheNextSleep(): Unit = runBlocking {
        adopt(rest(JSONObject().put("steps", 6)))
        val life = SubjectLife(context)
        val store = CompanionStore(context)
        val work = life.next(role, chat, System.currentTimeMillis())!!
        var calls = 0
        try {
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
                calls++
                if (calls == 3) error("梦中断了")
                dreamResponse(raw, "窗边有海风，已经实际经历的片段。")
            })
            fail()
        } catch (_: IllegalStateException) { }
        adopt(JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "到点醒来").put("evidence", JSONArray())))
        for (status in listOf("interrupted", "failed", "resume_authorized", "resume_claimed", "running")) {
            store.activityWrite(role, "dream_process", work.id, "pending") { it!!.put("status", status) }
            val recall = DreamRecall(context).pending(role, life.rest(role))!!
            assertTrue(recall.getString("text").contains("海风"))
            assertEquals(status, recall.getString("process_status"))
            assertFalse(recall.getString("source_notice").contains("续梦成功"))
            assertEquals(work.id, recall.getJSONObject("locator").getString("id"))
        }
        val frame = InnerStructureContext.prepare(context, role, chat, true, input = "醒后的梦境随记").internalStateFrame!!
        val recall = frame.materialSources.entries.single { JSONObject(it.value).optBoolean("waking_recall") }
        commit(frame, JSONObject().put("dream_understanding", JSONArray().put(JSONObject().put("id", "unfinished-recall")
            .put("expected_version", 0).put("dream_source", recall.key).put("meaning", "只记住已经经历的海风")
            .put("feeling", "梦没有做完，但片段还在").put("objects", JSONArray()).put("evidence", JSONArray().put(recall.key)))))
        // Report adoption commits the category journal first. Use the public read
        // path to replay it before inspecting the persisted interpretation.
        val understanding = InternalStateStore(context)
            .inspectCategory(role, chat, "dream_understanding", "unfinished-recall", 0)
            .getJSONObject("item")
        assertEquals(1, understanding.getInt("version"))
        assertEquals(work.id, understanding.getJSONObject("content").getString("dream_id"))
        assertEquals("只记住已经经历的海风", understanding.getJSONObject("content").getString("meaning"))
        store.activityWrite(role, "dream_process", work.id, "ready") { it!!.put("status", "resume_authorized").put("parent", "ready") }
        val nextRest = rest(JSONObject().put("steps", 6))
        nextRest.getJSONObject("rest").put("expected_version", 2)
        adopt(nextRest)
        val next = life.next(role, chat, System.currentTimeMillis())!!
        assertTrue(next.dream)
        assertNotEquals(work.id, next.id)
        assertThrows(IllegalStateException::class.java) { life.dreamChoice(role, work.id, "resume", "不能跨睡眠") }
    }

    @Test fun recoveredCommittedStepIsNotGeneratedAgainAndSleepDeadlineStopsRetries() = runBlocking {
        adopt(rest(JSONObject().put("steps", 6)))
        val life = SubjectLife(context)
        val store = CompanionStore(context)
        val work = life.next(role, chat, System.currentTimeMillis())!!
        try {
            var calls = 0
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
                if (++calls == 2) error("断开")
                dreamResponse(raw, "已经成功保存的场景")
            })
        } catch (_: IllegalStateException) { }
        // Reproduce process death after saveStep but before advancing next_step.
        store.activityWrite(role, "dream_process", work.id, "pending") { it!!.put("status", "running").put("next_step", 0) }
        life.recover(role)
        val retryAt = store.activityRead(role, "dream_process", work.id)!!.getLong("next_retry_at")
        val retry = life.next(role, chat, retryAt)!!
        var calls = 0
        ParticipatoryDreams(context).run(retry, ParticipatoryDreams.Model { _, raw, _ ->
            calls++
            assertTrue(JSONObject(raw).has("subject_material"))
            dreamResponse(raw, "我决定结束整个梦。", "end")
        })
        assertEquals(1, calls)
        val ended = store.activityRead(role, "dream_process", work.id)!!
        assertEquals("subject_ended", ended.getString("end_reason"))
        assertNull(life.next(role, chat, retryAt + 180_000))
        val restContent = life.rest(role)!!.getJSONObject("content")
        val failed = JSONObject(ended.toString()).put("status", "failed").put("next_retry_at", restContent.getLong("until"))
        assertFalse(DreamContinuation.retryDue(failed, restContent, restContent.getLong("until")))
    }

    @Test fun sleepDeadlineInterruptsAnUnfinishedCallButPreservesWakingRecall() = kotlinx.coroutines.test.runTest {
        val started = System.currentTimeMillis()
        val arrangement = rest(JSONObject().put("steps", 6))
        arrangement.getJSONObject("rest").put("until", started + 5_000)
        adopt(arrangement)
        val life = SubjectLife(context)
        val work = life.next(role, chat, started)!!
        var calls = 0
        try {
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
                if (++calls == 2) kotlinx.coroutines.delay(10_000)
                dreamResponse(raw, "已经生成的海边场景")
            }, clock = { started + testScheduler.currentTime })
            fail("the sleep deadline must still stop the request")
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { }
        val stopped = CompanionStore(context).activityRead(role, "dream_process", work.id)!!
        assertEquals("sleep_time_reached", stopped.getString("end_reason"))
        assertFalse(stopped.has("next_retry_at"))
        assertEquals(1, DreamArchive(context).segments(role, stopped).size)
        adopt(JSONObject().put("rest", JSONObject().put("expected_version", 1).put("state", "awake")
            .put("meaning", "按安排醒来").put("evidence", JSONArray())))
        assertTrue(DreamRecall(context).pending(role, life.rest(role))!!.getString("text").contains("海边"))
    }

}
