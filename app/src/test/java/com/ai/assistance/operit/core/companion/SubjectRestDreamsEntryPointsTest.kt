package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import android.net.Uri
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.api.chat.enhance.ConversationMarkupManager
import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.memory.DailyMemoryIndex
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.core.tools.*
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.data.backup.RawSnapshotBackupManager
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.util.stream.StreamCollector
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Model content below is simulated. Production request composition, hidden report parsing,
 * adoption, native query, SQLite and full snapshot backup/restore are exercised directly. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SubjectRestDreamsEntryPointsTest {
    private lateinit var context: Context
    private lateinit var role: String
    private lateinit var chat: String
    private lateinit var second: String
    private lateinit var handler: AIToolHandler
    @Before fun setup(): Unit = runBlocking {
        context = RuntimeEnvironment.getApplication()
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "梦测试", characterSetting = "初始参考"))
        InternalStateStore(context).configure(role, true)
        suspend fun window(): String {
            val c = ChatHistory(title = "私聊", messages = emptyList(), characterCardId = role)
            ChatHistoryManager.getInstance(context).saveChatHistory(c); return c.id
        }
        chat = window(); second = window()
        com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences(context)
        handler = AIToolHandler.getInstance(context)
        handler.registerDefaultTools(); registerAllTools(handler, context)
        handler.getToolPermissionSystem().saveMasterSwitch(PermissionLevel.ALLOW)
        handler.getToolPermissionSystem().saveToolPermission("companion_internal_state", PermissionLevel.ALLOW)
        CharacterCardManager.getInstance(context).setToolSelected(role, "builtin", "companion_internal_state", true)
    }
    private suspend fun request(window: String = chat, wake: Boolean = false) =
        InnerStructureContext.prepare(context, role, window, true, wake = wake, input = "延续此前的理解")
    private suspend fun submit(f: InternalStateFrame, fields: JSONObject): JSONObject {
        val report = JSONObject().put("frame_id", f.id).put("updates", JSONArray()).put("create", JSONArray())
        fields.keys().forEach { report.put(it, fields.get(it)) }
        val parser = InternalStateReportStream()
        assertEquals("正常表达", parser.append("<operit_state_report>$report</operit_state_report>正常表达") + parser.finish())
        return InnerStructureContext.submit(context, f, requireNotNull(parser.report))
    }
    private fun rest(state: String, version: Int) = JSONObject().put("expected_version", version)
        .put("state", state).put("meaning", "我选择暂歇或继续，未完成的事仍在").put("evidence", JSONArray())
    private fun dreaming() = JSONObject().put("rest", rest("resting", 0)).put("dream", JSONObject()
        .put("title", "海上的书房").put("content", "书页变成鲸鱼，窗外的月亮在倒着走。user在梦中没有认出我。")
        .put("sources", JSONArray()))
    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("invalid candidate accepted") } catch (_: IllegalArgumentException) {} catch (_: IllegalStateException) {}
    }
    private fun item(kind: String, id: String) = InternalStateStore(context).inspectCategory(role, chat, kind, id, 0).getJSONObject("item")
    private suspend fun readMaterial(window: String, kind: String, id: String): InternalStateFrame {
        val s = request(window); val f = requireNotNull(s.internalStateFrame)
        val tool = AITool("companion_internal_state", listOf(ToolParameter("action", "get"), ToolParameter("section", kind), ToolParameter("id", id)))
        val results = ToolExecutionManager.executeInvocations(listOf(ToolInvocation(tool, "", 0..0)), context,
            handler, handler.getOrCreatePackageManager(), object : StreamCollector<String> { override suspend fun emit(value: String) {} },
            callerCardId = role, callerChatId = window, subjectFrame = f, subjectRound = 0).results
        assertTrue(results.single().error, results.single().success)
        val turns = CurrentRequestContext.stage(listOf(PromptTurn(PromptTurnKind.USER, "查阅自己此前的梦")), s) +
            PromptTurn(PromptTurnKind.TOOL_RESULT, ConversationMarkupManager.buildToolResultMessage(results), "tools")
        return requireNotNull(CurrentRequestContext.internalStateFrame(SubjectToolMaterials.attach(turns, System.currentTimeMillis(), results, context)))
    }
    private suspend fun createDream(): String {
        val f = requireNotNull(request().internalStateFrame)
        submit(f, dreaming())
        return "dream-" + InnerStructure.hash(f.id)
    }
    private fun interpretation(source: String, version: Int = 0) = JSONObject().put("id", "first-understanding")
        .put("expected_version", version).put("dream_source", source).put("meaning", "这是梦，不是她真的不认识我；我想把那一点失落记下来")
        .put("feeling", "醒后仍有一点失落").put("objects", JSONArray().put("user")).put("evidence", JSONArray().put(source))

    private suspend fun repairSleepWithEndedPartialDream(withPlan: Boolean) {
        DreamSettings(context).saveTrigger(role, DreamTrigger.SUBJECT)
        val store = CompanionStore(context)
        val oldId = "dream:previous-session"
        store.activityWrite(role, "dream_process", oldId, "pending") {
            JSONObject().put("id", oldId).put("parent", "pending").put("owner", role).put("source_chat", chat)
                .put("at", System.currentTimeMillis() - 86_400_000).put("rest_session", "previous-session")
                .put("rest_version", 50).put("plan", JSONObject().put("steps", 6))
                .put("status", "ended").put("next_step", 10).put("end_reason", "not_completed")
        }
        store.activityWrite(role, "dream_step", "$oldId:10", oldId) {
            JSONObject().put("id", "$oldId:10").put("parent", oldId).put("owner", role).put("at", System.currentTimeMillis())
                .put("actor", "environment").put("step", 10).put("status", "partial").put("text", "")
                .put("raw_response", "保留未完成的旧梦片段")
        }
        val oldProcess = store.activityRead(role, "dream_process", oldId).toString()
        val oldStep = store.activityRead(role, "dream_step", "$oldId:10").toString()
        val frame = requireNotNull(request().internalStateFrame)
        val arrangement = rest("resting", 0).put("mode", "sleep").put("until", System.currentTimeMillis() + 3_600_000)
            .put("wake_sources", JSONArray().put("user_message").put("schedule"))
        if (withPlan) arrangement.put("dream_plan", JSONObject().put("steps", 4).put("theme_mode", "single"))
        val report = JSONObject().put("frame_id", frame.id).put("updates", JSONArray()).put("create", JSONArray()).put("rest", arrangement)
        val issue = try { submit(frame, JSONObject().put("rest", arrangement)); error("unsupported source accepted") }
            catch (e: InternalStateReportIssue) { e }
        assertEquals("rest.wake_sources[1]", issue.path)
        assertTrue(issue.hint.contains("schedule"))
        assertNull(SubjectLife(context).rest(role))
        val repair = requireNotNull(StateReportRepair.plan(issue, report, frame))
        val fixed = JSONObject(arrangement.toString()).put("wake_sources", JSONArray().put("user_message"))
        val output = "<operit_state_report>${JSONObject().put("rest", fixed)}</operit_state_report>"
        submit(frame, repair.apply(report, output))
        val saved = item("rest", "current").getJSONObject("content")
        assertEquals("resting", saved.getString("state")); assertEquals("sleep", saved.getString("mode"))
        assertEquals(arrangement.getLong("until"), saved.getLong("until"))
        assertEquals(withPlan, saved.has("dream_plan"))
        if (withPlan) {
            val work = requireNotNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
            assertTrue(work.dream); assertNotEquals(oldId, work.id)
            var calls = 0
            ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { _, raw, _ ->
                calls++
                val subject = JSONObject(raw).has("subject_material")
                JSONObject().put("actor", if (subject) "subject" else "environment")
                    .put("outcome", if (subject) "end" else "continue").put("text", "新梦里走到海边。").toString()
            })
            assertEquals(2, calls)
            assertEquals("completed", store.activityRead(role, "dream_process", work.id)!!.getString("status"))
            assertNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        } else assertNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("awake", 1)))
        assertEquals("awake", item("rest", "current").getJSONObject("content").getString("state"))
        if (withPlan) assertNotNull(DreamRecall(context).pending(role, item("rest", "current")))
        assertEquals(oldProcess, store.activityRead(role, "dream_process", oldId).toString())
        assertEquals(oldStep, store.activityRead(role, "dream_step", "$oldId:10").toString())
    }

    @Test fun pureSleepRepairsUnsupportedWakeSourceWithoutTouchingEndedPartialDream(): Unit = runBlocking {
        repairSleepWithEndedPartialDream(false)
    }

    @Test fun sleepDreamWakeAndRecallContinueAfterRepairWithEndedPartialDream(): Unit = runBlocking {
        repairSleepWithEndedPartialDream(true)
    }

    @Test fun privateArchiveProjectionSkipsUnrelatedStateAndReplaysInterruptedIndex(): Unit = runBlocking {
        val id = createDream()
        val store = CompanionStore(context)
        val before = InternalStateStore(context).read(role)
        val rest = item("rest", "current").toString()
        val dream = item("dream", id).toString()
        val projection = store.readPrivateCategories(role)
        assertEquals(SubjectStateBoundary.revision(before), SubjectStateBoundary.revision(projection))
        assertEquals(before.optLong("material_query_cursor"), projection.optLong("material_query_cursor"))
        assertEquals(before.getJSONObject("foundation_state").getInt("schema"), store.foundationSchema(role))
        assertEquals(SubjectRestDreams.materials(before, "", chat).map { it.toString() },
            SubjectRestDreams.materials(projection, "", chat).map { it.toString() })
        assertFalse(projection.has("events"))
        assertFalse(projection.has("versions"))
        assertFalse(projection.has("semantic_reports"))
        assertFalse(projection.has("foundation_state"))
        assertEquals(rest, CategoryEvents.row(projection, "rest", "current").toString())
        // Fault injection: the AtomicFile commit survived, but its SQL index did not.
        // Recovery must use that commit, not a stale UI cache or a new psychological update.
        val dbFile = java.io.File(context.filesDir, "companion/internal-state-history.sqlite")
        android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.path, null, 0).use { db ->
            db.execSQL("DELETE FROM category_current WHERE scope=?", arrayOf("internal-state:$role"))
            db.execSQL("DELETE FROM category_commits WHERE scope=?", arrayOf("internal-state:$role"))
        }
        val reopened = CompanionStore(context).readPrivateCategories(role)
        assertEquals(rest, CategoryEvents.row(reopened, "rest", "current").toString())
        assertEquals(dream, item("dream", id).toString())
        assertEquals(rest, SubjectLife(context).rest(role).toString())
        assertEquals(before.toString(), InternalStateStore(context).read(role).toString())
        val other = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "另一位"))
        assertNull(CategoryEvents.row(store.readPrivateCategories(other), "rest", "current"))
        withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(other)) {
            rejected { store.readPrivateCategories(role) }
        }
    }

    @Test fun firstWakingRequestReceivesActualRecallAndCanAdoptUnderstanding() = runBlocking {
        val id = createDream()
        assertFalse(request().internalStateFrame!!.materialSources.values.any { JSONObject(it).optBoolean("waking_recall") })
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("awake", 1)))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        assertTrue(work.id.startsWith("wake-dream:"))
        val frame = request(wake = true).internalStateFrame!!
        val recall = frame.materialSources.entries.single { JSONObject(it.value).optBoolean("waking_recall") }
        assertEquals(id, JSONObject(recall.value).getJSONObject("locator").getString("id"))
        val full = DreamArchive(context).detail(role, "dream", id)!!.getJSONArray("segments").getJSONObject(0).getString("text")
        assertEquals(item("dream", id).getJSONObject("content").getString("content"), full)
        assertEquals(1, DreamArchive(context).page(role, 0).getJSONArray("items").length())
        withContext(com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(role)) {
            rejected { DreamArchive(context).detail(role, "dream", id) }
        }
        DreamRecall(context).delivered(frame)
        submit(frame, JSONObject().put("dream_understanding", JSONArray().put(interpretation(recall.key))))
        val next = request().internalStateFrame!!
        assertFalse(next.materialSources.values.any { JSONObject(it).optBoolean("waking_recall") })
        assertEquals(1, item("dream_understanding", "first-understanding").getInt("version"))
    }

    @Test fun onlyTheOpeningSceneGetsPublishedMemoryAndRetryKeepsTheOriginalDraw(): Unit = runBlocking {
        DreamSettings(context).saveTrigger(role, DreamTrigger.SUBJECT)
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("resting", 0)
            .put("mode", "sleep").put("until", System.currentTimeMillis() + 3_600_000)
            .put("dream_plan", JSONObject().put("theme_mode", "single"))))
        val work = requireNotNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        assertTrue(work.dream)
        val index = DailyMemoryIndex(context)
        val text = "院子里种过一棵枇杷树"
        index.put(role, "secret-id", 1, "secret-title", text, emptyList(), "event", 1, 5, "", null, JSONArray())
        DailyMemoryStore(context).registerRecord(role, "secret-id", 1, JSONObject().put("title", "secret-title")
            .put("kind", "event").put("importance", 0.5).put("layer", 1).put("protected", false)
            .put("state", "active"), 1, "op", 5)
        val disabled = JSONObject().put("anchor", JSONObject().put("source_kinds", JSONArray().put("chat")))
        assertTrue(DreamMaterials.opening(context, role, chat, disabled, kotlin.random.Random(1)).isEmpty())
        val fixed = JSONObject().put("anchor", JSONObject().put("selected", JSONArray().put(JSONObject().put("kind", "memory"))))
        assertTrue(DreamMaterials.opening(context, role, chat, fixed, kotlin.random.Random(1)).isEmpty())
        val dreams = ParticipatoryDreams(context)
        try {
            dreams.run(work, ParticipatoryDreams.Model { _, raw, _ ->
                assertTrue(raw.contains(text))
                throw java.io.IOException("offline")
            })
            fail("first scene should have stopped")
        } catch (_: java.io.IOException) { }
        // The index has moved on. Retrying the exact opening must keep the saved excerpt.
        index.put(role, "secret-id", 2, "secret-title", "改写后的内容", emptyList(), "event", 1, 6, "", null, JSONArray())
        val life = SubjectLife(context)
        life.dreamChoice(role, work.id, "resume", "继续刚才的梦")
        val resumed = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        assertEquals(work.id, resumed.id)
        var calls = 0
        dreams.run(resumed, ParticipatoryDreams.Model { _, raw, _ ->
            val input = JSONObject(raw)
            val subject = input.has("subject_material")
            assertFalse(raw.contains("secret-id")); assertFalse(raw.contains("secret-title"))
            assertFalse(raw.contains("改写后的内容"))
            assertEquals(calls == 0, raw.contains(text))
            if (subject) assertFalse(input.has("dream_ingredients"))
            else assertEquals(if (calls == 0) 1 else 0, input.getJSONObject("dream_ingredients").getJSONArray("materials").length())
            calls++
            JSONObject().put("actor", if (subject) "subject" else "environment")
                .put("outcome", if (calls == 4) "end" else "continue").put("text", "树叶摇动。").toString()
        })
        assertEquals(4, calls)
    }

    @Test fun forcedPresetGuidesOnlyEnvironmentAndSubjectReceivesActualScenes(): Unit = runBlocking {
        DreamSettings(context).saveTrigger(role, DreamTrigger.SUBJECT)
        val fixed = JSONObject().put("id", "memory:private-id:0").put("record_id", "private-id")
            .put("owner", role).put("kind", "memory").put("title", "private-title")
            .put("text", "海边书店的钟停了，必须找到它停下的原因")
            .put("locator", JSONObject().put("id", "private-id")).put("source_hash", "snapshot-hash")
        DreamNightPreset(context).save(role, null, "沿着旧书店里的线索寻找失散的人", "冒险", "heavy", "short",
            now = System.currentTimeMillis() - 1, forceDream = true, selected = listOf(fixed), sourceKinds = emptySet())
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("resting", 0)
            .put("mode", "sleep").put("until", System.currentTimeMillis() + 3_600_000)))
        assertFalse(item("rest", "current").getJSONObject("content").has("dream_plan"))
        val work = requireNotNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        assertTrue(work.dream)
        var calls = 0
        ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { system, raw, _ ->
            val input = JSONObject(raw)
            if (input.has("subject_material")) {
                assertFalse(input.has("dream_design")); assertFalse(input.has("pace"))
                assertFalse(input.has("interlude_themes")); assertFalse(input.has("total_turns"))
                assertFalse(raw.contains("沿着旧书店里的线索寻找失散的人"))
                assertFalse(raw.contains(fixed.getString("text")))
                assertFalse(raw.contains("查看下一条线索"))
                assertFalse(system.contains("贯穿整场梦"))
                assertFalse(system.contains("数个完整段落"))
                assertTrue(raw.contains("初始参考"))
            } else {
                val anchor = input.getJSONObject("dream_design").getJSONObject("anchor")
                assertEquals("沿着旧书店里的线索寻找失散的人", anchor.getString("material"))
                assertEquals(fixed.getString("text"), anchor.getJSONArray("fixed_materials").getJSONObject(0).getString("text"))
                assertTrue(system.contains("贯穿整场梦"))
            }
            assertFalse(raw.contains("private-id")); assertFalse(raw.contains("private-title"))
            assertFalse(raw.contains("force_dream")); assertFalse(raw.contains("saved_at"))
            assertEquals(calls, input.getJSONArray("story_so_far").length())
            if (calls > 0) assertTrue(raw.contains("已走到第${calls - 1}处"))
            val n = calls++
            JSONObject().put("actor", if (input.has("subject_material")) "subject" else "environment")
                .put("outcome", "continue").put("text", "已走到第${n}处，沿着书店里的线索继续找人。")
                .put("continuity", JSONObject().put("happened", "已走到第${n}处").put("unresolved", "人还未找到").put("next", "查看下一条线索")).toString()
        })
        assertEquals(6, calls)
        val store = CompanionStore(context)
        val process = requireNotNull(store.activityRead(role, "dream_process", work.id))
        assertEquals("completed", process.getString("status"))
        assertTrue(process.toString().contains("private-id")) // host audit retains exact provenance
        val subjectSources = store.activityRead(role, "dream_step", "${work.id}:1")!!.getJSONArray("source_regions")
        assertEquals(setOf("自身状态", "梦中已发生场景"),
            (0 until subjectSources.length()).map { subjectSources.getString(it) }.toSet())
        val publicProcess = SubjectLife(context).page(role, "dream_process", 0, work.id).toString()
        val publicSteps = SubjectLife(context).page(role, "dream_step", 0, work.id).toString()
        assertFalse(publicProcess.contains("private-id")); assertFalse(publicSteps.contains("private-id"))
        assertFalse(publicProcess.contains("沿着旧书店里的线索寻找失散的人"))
        assertFalse(publicSteps.contains("查看下一条线索"))
        assertTrue(publicSteps.contains("记忆")); assertTrue(publicSteps.contains("梦境原创素材"))
        assertNull(SubjectLife(context).next(role, chat, System.currentTimeMillis()))
        assertEquals("used", DreamNightPreset(context).read(role)!!.getString("status"))
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("awake", 1)))
        val recall = requireNotNull(DreamRecall(context).pending(role, item("rest", "current")))
        assertTrue(recall.toString().contains("source_regions")); assertFalse(recall.toString().contains("private-id"))
    }

    @Test fun strongEpisodeFromTodayTriggersSleepWithoutAnExplicitPlan() = runBlocking {
        val input = InnerStructureContext.prepare(context, role, chat, true, input = "今天找到了一件非常期待的事").internalStateFrame!!
        val event = JSONObject().put("op", "appraise").put("id", "waking-stimulus")
            .put("expected_version", 0).put("category_ref", "foundation:emotion:joy")
            .put("objects", JSONArray()).put("goals", JSONArray()).put("intensity", 0.88)
            .put("attention", "foreground").put("status", "processing")
            .put("importance", "今天很在意").put("long_term_impact", "想接着探索")
            .put("understanding", "今天找到了一件非常期待的事").put("basis", "input")
            .put("reason", "看到期待的事").put("evidence", JSONArray().put(input.eventIds.last()))
        submit(input, JSONObject().put("episodes", JSONArray().put(event)))
        DreamSettings(context).saveTrigger(role, DreamTrigger.STIMULUS)
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("resting", 0)
            .put("mode", "sleep").put("until", System.currentTimeMillis() + 3_600_000)))
        val saved = item("rest", "current").getJSONObject("content")
        assertEquals("waking-stimulus", saved.getJSONObject("dream_stimulus").getString("id"))
        assertTrue(saved.has("dream_plan"))
        val work = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
        assertTrue(work.dream)
        var sawStimulus = false
        var providedMood = false
        ParticipatoryDreams(context).run(work, ParticipatoryDreams.Model { system, raw, _ ->
            val message = JSONObject(raw)
            sawStimulus = sawStimulus || raw.contains("waking-stimulus") || raw.contains("今天找到了一件非常期待的事")
            assertFalse(system.contains("waking-stimulus") || system.contains("今天找到了一件非常期待的事"))
            if (message.has("subject_material")) {
                assertFalse(message.has("dream_ingredients"))
            } else {
                val cue = message.getJSONObject("dream_ingredients").getJSONArray("inner_state").getJSONObject(0)
                assertEquals("强烈感受", cue.getString("source_region"))
                assertTrue(cue.getString("text").contains("喜悦"))
                assertFalse(cue.has("id") || cue.has("locator"))
                providedMood = true
            }
            JSONObject().put("actor", if (message.has("subject_material")) "subject" else "environment")
                .put("outcome", if (message.has("subject_material")) "end" else "continue")
                .put("text", "看到一个熟悉的地方。").toString()
        })
        assertFalse(sawStimulus)
        assertTrue(providedMood)
        val archive = DreamArchive(context).detail(role, "dream_process", work.id)!!.getJSONArray("segments")
        assertEquals(2, archive.length())
    }

    @Test fun crossNightContinuationFreezesOnlyLivedScenesAndWakesWithItsOwnSource(): Unit = runBlocking {
        fun wakingSource(frame: InternalStateFrame, step: String) = frame.materialSources.entries
            .filter { JSONObject(it.value).optBoolean("waking_recall") }
            .also { assertEquals("$step waking source count", 1, it.size) }.single()
        val life = SubjectLife(context)
        val store = CompanionStore(context)
        val runner = ParticipatoryDreams(context)
        DreamSettings(context).saveTrigger(role, DreamTrigger.SUBJECT)
        suspend fun sleep(version: Int): SubjectLife.Work {
            submit(request().internalStateFrame!!, JSONObject().put("rest", rest("resting", version)
                .put("mode", "sleep").put("until", System.currentTimeMillis() + 3_600_000)
                .put("dream_plan", JSONObject().put("theme_mode", "single"))))
            return requireNotNull(life.next(role, chat, System.currentTimeMillis())).also { assertTrue(it.dream) }
        }
        val script = "没有演出的预设：明天地板会变成云"
        DreamNightPreset(context).save(role, null, script, "日常", "normal", "custom", interactions = 1)
        val first = sleep(0)
        runner.run(first, ParticipatoryDreams.Model { _, raw, _ ->
            if (JSONObject(raw).has("subject_material")) {
                assertFalse(raw.contains(script))
                """{"actor":"subject","outcome":"end","text":"我收好那枚铜铃。"}"""
            } else {
                assertTrue(raw.contains(script))
                """{"actor":"environment","outcome":"continue","text":"窗台上有一枚铜铃。"}"""
            }
        })
        life.finish(first, "completed")
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("awake", 1)))
        val waking = request(wake = true).internalStateFrame!!
        val original = wakingSource(waking, "first sleep")
        assertEquals(first.id, JSONObject(original.value).getJSONObject("locator").getString("id"))
        DreamRecall(context).delivered(waking)
        submit(waking, JSONObject().put("dream_understanding", JSONArray().put(interpretation(original.key)
            .put("objects", JSONArray()).put("feeling", "好奇")
            .put("meaning", "还想听听铜铃的声音").put("recurrence", "continue"))))
        // Query immediately through the same archive entry point the subject sees.
        val presented = item("dream_process", first.id)
        assertEquals("continue", presented.getJSONObject("dream_review").getString("recurrence"))
        val reviewed = requireNotNull(store.activityRead(role, "dream_process", first.id))
        assertEquals(presented.getInt("version"), reviewed.getInt("version"))
        assertEquals("continue", reviewed.getJSONObject("dream_review").getString("recurrence"))

        // A second sleep gets a new process. Force only the random draw, never the archive or result.
        val secondSleep = sleep(2)
        assertNotEquals(first.id, secondSleep.id)
        val chooseOld = object : kotlin.random.Random() {
            override fun nextBits(bitCount: Int) = 0
        }
        var frozen: String? = null
        try {
            runner.run(secondSleep, ParticipatoryDreams.Model { _, raw, _ ->
                assertFalse(raw.contains(script) || raw.contains(first.id))
                val opening = JSONObject(raw).getJSONObject("dream_ingredients")
                val fragment = opening.getJSONArray("inner_state").objects().single { it.optString("source_region") == "旧梦片段" }
                assertTrue(fragment.getString("text").contains("铜铃"))
                frozen = opening.toString()
                throw java.io.IOException("opening interrupted")
            }, random = chooseOld)
            fail("interrupted scene must wait for a retry")
        } catch (_: java.io.IOException) { }
        assertNotNull(frozen)
        life.dreamChoice(role, secondSleep.id, "resume", "从本次开场续接")
        val retry = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        assertEquals(secondSleep.id, retry.id)
        val noDraw = object : kotlin.random.Random() {
            override fun nextBits(bitCount: Int): Int = error("retry drew new material")
        }
        ParticipatoryDreams(context).run(retry, ParticipatoryDreams.Model { _, raw, _ ->
            assertFalse(raw.contains(script) || raw.contains(first.id))
            if (JSONObject(raw).has("subject_material")) {
                assertFalse(raw.contains("旧梦片段") || raw.contains("铜铃"))
                """{"actor":"subject","outcome":"end","text":"我走向那一片花海。"}"""
            } else {
                assertEquals(frozen, JSONObject(raw).getJSONObject("dream_ingredients").toString())
                """{"actor":"environment","outcome":"continue","text":"一片花海在风里响起来。"}"""
            }
        }, random = noDraw)
        life.finish(retry, "completed")
        val completed = requireNotNull(store.activityRead(role, "dream_process", retry.id))
        assertEquals("completed", completed.getString("status"))
        assertNotEquals(reviewed.getString("rest_session"), completed.getString("rest_session"))
        assertEquals(reviewed.toString(), store.activityRead(role, "dream_process", first.id).toString())
        val link = completed.getJSONObject("cross_night")
        assertEquals(role, link.getString("owner"))
        assertEquals("dream_process", link.getString("kind"))
        assertEquals(first.id, link.getString("id"))
        assertEquals(reviewed.getInt("version"), link.getInt("version"))
        assertEquals("continue", link.getString("mode"))
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("awake", 3)))
        val after = request(wake = true).internalStateFrame!!
        val delivered = wakingSource(after, "second sleep")
        val recall = JSONObject(delivered.value)
        assertEquals(retry.id, recall.getJSONObject("locator").getString("id"))
        assertEquals(first.id, recall.getJSONObject("cross_night").getString("id"))
        assertTrue(recall.getString("text").contains("花海"))
        assertFalse(recall.getString("text").contains("铜铃"))
        DreamRecall(context).delivered(after)
        submit(after, JSONObject().put("dream_understanding", JSONArray().put(interpretation(delivered.key)
            .put("objects", JSONArray()).put("feeling", "平静")
            .put("id", "after-new-sleep").put("meaning", "我想保留这个梦，暂时不再重梦。")
            .put("recurrence", "pause"))))
        val meaning = item("dream_understanding", "after-new-sleep")
        assertEquals(retry.id, meaning.getJSONArray("origins").objects().single().getString("id"))
        assertEquals("pause", store.activityRead(role, "dream_process", retry.id)!!
            .getJSONObject("dream_review").getString("recurrence"))
        assertNull(DreamRecall(context).pending(role, item("rest", "current")))

        // Even a favorable draw cannot resurrect either the paused sequel or the original invitation.
        val fresh = sleep(4)
        runner.run(fresh, ParticipatoryDreams.Model { _, raw, _ ->
            assertFalse(raw.contains("铜铃") || raw.contains("花海") || raw.contains(script))
            if (JSONObject(raw).has("subject_material"))
                """{"actor":"subject","outcome":"end","text":"我沿着小路走。"}"""
            else """{"actor":"environment","outcome":"continue","text":"远处是雪山。"}"""
        }, random = chooseOld)
        life.finish(fresh, "completed")
        assertFalse(store.activityRead(role, "dream_process", fresh.id)!!.has("cross_night"))
    }

    @Test fun dreamSubjectKeepsAdoptedSelfAndActualFeelingsForThePersonInTheScene(): Unit = runBlocking {
        suspend fun adopt(record: JSONObject) {
            val candidate = "candidate:${record.getString("id")}"
            submit(request().internalStateFrame!!, JSONObject().put("inner", JSONArray().put(JSONObject()
                .put("op", "propose").put("id", candidate).put("record", record).put("expected_version", 0)
                .put("origin", "initial_configuration").put("evidence", JSONArray().put("config:role_prompt"))
                .put("reason", "保存自己的明确认识"))))
            val pending = InnerStructure.candidate(InternalStateStore(context).read(role), candidate)!!
            val action = JSONObject().put("op", "adopt").put("id", candidate).put("reason", "明确采用")
            if (record.getString("family") in InnerStructure.identityFamilies) action.put("development", JSONObject()
                .put("account", "采用这份自我认识").put("before", pending.get("before")).put("after", record)
                .put("anchors", JSONArray().put(JSONObject().put("ref", "config:role_prompt").put("quote", "初始参考")
                    .put("interpretation", "以原配置为来源，由自己明确采用"))))
            val frame = nativeInnerRead(context, request().internalStateFrame!!, "inner_pending", candidate)
            submit(frame, JSONObject().put("inner", JSONArray().put(action)))
        }
        fun record(id: String, family: String, description: String) = JSONObject().put("id", id)
            .put("family", family).put("kind", id).put("description", description).put("status", "active")
        adopt(record("dream-personality", "personality", "我习惯先观察再自主决定"))
        adopt(record("dream-self", "self_knowledge", "我是持续保有自己的经历和立场的梦测试"))
        adopt(record("dream-relation", "relation", "这是我与她的既有关系").put("object_ref", "user")
            .put("label", "亲近的人").put("understanding", "熟悉且信任，但也会意见不同").put("feeling", "牵挂和亲近"))
        adopt(record("dream-feeling", "feeling", "之前的分歧还在心里").put("object_ref", "user")
            .put("unresolved", true).put("current_state", "想靠近也有一点委屈"))
        val f = request().internalStateFrame!!
        submit(f, JSONObject().put("episodes", JSONArray().put(JSONObject().put("op", "appraise").put("id", "dream-worry")
            .put("expected_version", 0).put("category_ref", "foundation:emotion:sadness")
            .put("objects", JSONArray().put("user")).put("goals", JSONArray()).put("intensity", 0.6)
            .put("attention", "foreground").put("status", "unresolved").put("importance", "在意这段关系")
            .put("long_term_impact", "仍想理解她").put("understanding", "我对user还有一点委屈")
            .put("basis", "input").put("reason", "当时的感受").put("evidence", JSONArray().put(f.eventIds.last())))))
        DreamNightPreset(context).save(role, null, "未来剧情不可提前告知主体", "日常", "normal", "short",
            now = System.currentTimeMillis() - 1, forceDream = true, sourceKinds = emptySet())
        submit(request().internalStateFrame!!, JSONObject().put("rest", rest("resting", 0)
            .put("mode", "sleep").put("until", System.currentTimeMillis() + 3_600_000)))
        val before = InternalStateStore(context).read(role).toString()
        var subjectCalls = 0
        val life = SubjectLife(context)
        val work = requireNotNull(life.next(role, chat, System.currentTimeMillis()))
        val dreams = ParticipatoryDreams(context)
        dreams.run(work,
            ParticipatoryDreams.Model { _, raw, _ ->
                val input = JSONObject(raw)
                val subject = input.has("subject_material")
                if (subject) {
                    subjectCalls++
                    val material = input.getJSONObject("subject_material")
                    assertTrue(material.getBoolean("identity_established"))
                    assertTrue(raw.contains("我习惯先观察再自主决定"))
                    assertTrue(raw.contains("持续保有自己的经历"))
                    val user = material.getJSONArray("relationships").objects().single()
                    assertEquals("user", user.getString("object_ref"))
                    assertEquals("亲近的人", user.getString("label"))
                    assertEquals("熟悉且信任，但也会意见不同", user.getString("understanding"))
                    assertEquals("牵挂和亲近", user.getString("feeling"))
                    assertTrue(raw.contains("想靠近也有一点委屈"))
                    assertFalse(raw.contains("初始参考")); assertFalse(raw.contains("未来剧情不可提前告知主体"))
                    assertFalse(material.has("episodes"))
                    assertFalse(raw.contains("dream-worry"))
                    assertFalse(raw.contains("之前的分歧还在心里"))
                    assertTrue(SubjectMaterialBudget.estimate(material.toString()) <= SubjectMaterialBudget.DEFAULT_TOKENS)
                } else {
                    assertFalse(raw.contains("熟悉且信任，但也会意见不同"))
                    assertFalse(raw.contains("牵挂和亲近"))
                }
                JSONObject().put("actor", if (subject) "subject" else "environment").put("outcome", "continue")
                    .put("text", if (subject) "我看着她，选择先坐下来。"
                        else if (input.getInt("turn") == 1) "user推开门走来，停在窗边。" + "窗外的海面反射着柔和的光。".repeat(20)
                        else "她看着你，坐到一旁。").toString()
            })
        assertEquals(3, subjectCalls)
        assertEquals(before, InternalStateStore(context).read(role).toString())
        life.finish(work, "completed")

        // The last exchange contains only pronouns. Neither it nor the new scene names the user.
        val later = System.currentTimeMillis() + DreamSeries.INTERVAL + 1
        val question = requireNotNull(life.next(role, chat, later))
        assertNotNull(question.question)
        dreams.run(question, ParticipatoryDreams.Model { _, raw, _ ->
            assertTrue(raw.contains("熟悉且信任，但也会意见不同"))
            "CONTINUE"
        }, clock = { later })
        val continuation = requireNotNull(life.next(role, chat, later))
        var resumed = false
        dreams.run(continuation, ParticipatoryDreams.Model { _, raw, _ ->
            val input = JSONObject(raw)
            assertFalse(input.getJSONArray("previous_dream_ending").toString().contains("user"))
            if (input.has("subject_material")) {
                val user = input.getJSONObject("subject_material").getJSONArray("relationships").objects().single()
                assertEquals("熟悉且信任，但也会意见不同", user.getString("understanding"))
                resumed = true
                """{"actor":"subject","outcome":"end","text":"我决定醒来。"}"""
            } else {
                assertFalse(raw.contains("牵挂和亲近"))
                """{"actor":"environment","outcome":"continue","text":"屋里只有一位陌生人。"}"""
            }
        }, clock = { later })
        assertTrue(resumed)
    }

    @Test fun normalPrivateDreamThenWakingUnderstandingSurvivesWindowsAndReopen(): Unit = runBlocking {
        InternalStateStore(context).materialBudget(role, chat, 16384)
        val id = createDream()
        val dream = item("dream", id)
        assertEquals("DREAM_NOT_REALITY", dream.getJSONObject("content").getString("reality"))
        assertEquals(0, dream.getJSONObject("content").getJSONObject("source_bindings").length())
        val frame = readMaterial(second, "dream", id)
        val source = frame.materialSources.entries.first { JSONObject(it.value).optString("type") == "dream_not_reality" }.key
        assertTrue(frame.materialSources.values.any { JSONObject(it).optJSONObject("locator")?.optString("kind") == "rest" })
        val fields = JSONObject().put("rest", rest("awake", 1)).put("dream_understanding", JSONArray().put(interpretation(source)))
        submit(frame, fields); submit(frame, fields)
        assertEquals(1, item("dream_understanding", "first-understanding").getInt("version"))
        val next = requireNotNull(request(chat, wake = true).internalStateFrame)
        assertTrue(next.materialSources.values.any { it.contains("醒后仍有一点失落") })
        // A simulated later interpretation can change the ordinary adopted feeling structure,
        // without a technical dream-success signal selecting any emotion on the model's behalf.
        val feeling = JSONObject().put("id", "after-dream").put("family", "feeling").put("kind", "梦后余波")
            .put("description", "梦不是真实行为，但我确实还在理解它").put("status", "active")
            .put("unresolved", true).put("current_state", "一点失落，不是对现实行为的指控")
        val proposal = JSONObject().put("op", "propose").put("id", "feeling-proposal").put("record", feeling)
            .put("expected_version", 0).put("origin", "subject_development").put("reason", "醒后自己的解释")
            .put("evidence", JSONArray().put(source))
        // Read the exact dream when a prior receipt competes for the shared material budget.
        val proposing = readMaterial(second, "dream", id)
        submit(proposing, JSONObject().put("inner", JSONArray().put(proposal)))
        val adopting = nativeInnerRead(context, requireNotNull(request().internalStateFrame), "inner_pending", "feeling-proposal")
        submit(adopting, JSONObject().put("inner", JSONArray().put(JSONObject().put("op", "adopt")
            .put("id", "feeling-proposal").put("reason", "明确采用这份感受解释"))))
        val continued = request(second)
        assertTrue(continued.state.contains("不是对现实行为的指控"))
        val group = com.ai.assistance.operit.data.preferences.CharacterGroupCardManager.getInstance(context)
            .createCharacterGroupCard(CharacterGroupCard("", "群", members = listOf(GroupMemberConfig(role))))
        val publicChat = ChatHistory(title = "群聊", messages = emptyList(), characterGroupId = group)
        ChatHistoryManager.getInstance(context).saveChatHistory(publicChat)
        val publicRequest = InnerStructureContext.prepare(context, role, publicChat.id, true, input = "群聊继续")
        assertFalse(publicRequest.state.contains("不是对现实行为的指控"))
        val publicRead = InternalStateStore(context).inspectCategory(role, publicChat.id, "inner", "after-dream", 0)
        assertFalse(publicRead.toString().contains("梦不是真实行为"))
        assertTrue(publicRead.getJSONObject("item").getBoolean("private_material_omitted"))
        assertEquals("awake", item("rest", "current").getJSONObject("content").getString("state"))
        // New store/request instances reopen real persisted heads; no in-memory dream cache.
        assertEquals(id, InternalStateStore(context).inspectCategory(role, second, "dream", id, 0).getJSONObject("item").getString("id"))
        val messages = ChatHistoryManager.getInstance(context).loadChatMessages(chat)
        assertTrue(messages.isEmpty()) // Internal dream generation is not a public chat send.
    }

    @Test fun dreamWithoutRealityEvidenceIsValidButWithoutRestIsAtomicRejection(): Unit = runBlocking {
        val f = requireNotNull(request().internalStateFrame)
        rejected { submit(f, JSONObject().put("dream", dreaming().getJSONObject("dream"))) }
        assertEquals(0, InternalStateStore(context).inspectCategory(role, chat, "dream", null, 0).getJSONArray("items").length())
        submit(f, dreaming())
        assertEquals(1, item("rest", "current").getInt("version"))
    }

    @Test fun wakingReviewArchivesDreamButKeepsItsAdoptedAftereffectAndRelevantIndex(): Unit = runBlocking {
        val states = InternalStateStore(context)
        states.materialBudget(role, chat, 16384)
        val id = createDream()
        var f = readMaterial(second, "dream", id)
        var source = f.materialSources.entries.first { JSONObject(it.value).optString("type") == "dream_not_reality" }.key
        submit(f, JSONObject().put("rest", rest("awake", 1)).put("dream_understanding", JSONArray().put(
            interpretation(source).put("retention", "active").put("retain_until", System.currentTimeMillis() + 172800000L)
                .put("keywords", JSONArray().put("月亮鲸鱼")))))
        f = readMaterial(chat, "dream", id)
        source = f.materialSources.entries.first { JSONObject(it.value).optString("type") == "dream_not_reality" }.key
        fun episode(name: String, category: String) = JSONObject().put("op", "appraise").put("id", name)
            .put("expected_version", 0).put("category_ref", category).put("objects", JSONArray().put("self"))
            .put("goals", JSONArray()).put("intensity", 0.8).put("importance", "梦后的真实感受")
            .put("long_term_impact", "可能影响今天的探索").put("attention", "foreground").put("status", "unresolved")
            .put("understanding", "知道那是梦，仍想弄清这份余韵").put("basis", "recollection")
            .put("reason", "受控模拟主体解释，程序不替主体选择情绪").put("evidence", JSONArray().put(source))
        submit(f, JSONObject().put("episodes", JSONArray().put(episode("dream-mood", "foundation:emotion:joy"))
            .put(episode("dream-curiosity", "foundation:drive:exploration"))))
        f = readMaterial(chat, "dream", id)
        f = nativeInnerRead(context, f, "episode", "dream-mood")
        f = nativeInnerRead(context, f, "episode", "dream-curiosity")
        source = f.materialSources.entries.first { JSONObject(it.value).optString("type") == "dream_not_reality" }.key
        val union = JSONObject().put("id", "dream-continuation").put("expected_version", 0).put("status", "active")
            .put("members", JSONArray(listOf("dream-mood", "dream-curiosity").map {
                JSONObject().put("kind", "episode").put("id", it).put("version", 1)
            })).put("objects", JSONArray()).put("evidence", JSONArray().put(source))
            .put("interpretation", "这份好奇牵住了梦后的愉快，暂时保持，不把梦当现实")
            .put("decision", "以后相关探索可再考虑这个感受")
            .put("effects", JSONArray().put(JSONObject().put("from", "episode:dream-curiosity").put("to", "episode:dream-mood")
                .put("meaning", "主体选择持续保持，后续可以改变").put("time_rule", JSONObject().put("curve", "hold"))))
        submit(f, JSONObject().put("unions", JSONArray().put(union)))
        val saved = states.read(role)
        val mood = CategoryEvents.row(saved, "episode", "dream-mood")!!
        val anchorAt = CategoryEvents.row(saved, "union", "dream-continuation")!!.getLong("at")
        val actualAnchor = CategoryEvents.timeView(saved, mood, anchorAt).getJSONObject("time_projection").getDouble("intensity")
        assertTrue(actualAnchor > 0)
        assertEquals(actualAnchor, CategoryEvents.timeView(saved, mood, anchorAt + 259200000L)
            .getJSONObject("time_projection").getDouble("intensity"), 0.00001)
        f = readMaterial(second, "dream", id)
        f = nativeInnerRead(context, f, "dream_understanding", "first-understanding")
        source = f.materialSources.entries.first { JSONObject(it.value).optString("type") == "dream_not_reality" }.key
        submit(f, JSONObject().put("dream_understanding", JSONArray().put(interpretation(source, 1).put("retention", "archive"))))
        assertTrue(DreamShelf.archived(item("dream", id), System.currentTimeMillis()))
        val ordinary = SubjectRestDreams.materials(states.read(role), "unrelatedzzzzzz", second)
        assertFalse(ordinary.any { it.optString("type") == "dream_index" && it.getJSONObject("locator").getString("id") == id })
        val remembered = InnerStructureContext.prepare(context, role, second, true, input = "想起月亮鲸鱼的梦")
        assertTrue(remembered.state.contains("dream_index"))
        assertTrue(remembered.state.contains("subject_adopted_time_rule"))
        assertTrue(requireNotNull(remembered.internalStateFrame).materialSources.values.map(::JSONObject)
            .filter { it.optString("type") == "dream_index" }.all { !it.toString().contains("书页变成鲸鱼") })
        assertEquals(1, item("episode", "dream-mood").getInt("version"))
        assertTrue(item("dream", id).getJSONObject("content").getString("content").contains("书页变成鲸鱼"))
    }

    @Test fun duplicatedReportDoesNotGenerateSecondDreamAndStaleReportCannotOverwrite(): Unit = runBlocking {
        val f = requireNotNull(request().internalStateFrame)
        val fields = dreaming(); submit(f, fields); submit(f, fields)
        assertEquals(1, InternalStateStore(context).inspectCategory(role, chat, "dream", null, 0).getJSONArray("items").length())
        rejected { submit(f, JSONObject().put("rest", rest("awake", 0))) }
        assertEquals("resting", item("rest", "current").getJSONObject("content").getString("state"))
    }

    @Test fun rereadingDreamDoesNotAdoptFeelingOrWakeSubject(): Unit = runBlocking {
        val id = createDream()
        repeat(3) { readMaterial(second, "dream", id) }
        assertEquals(1, item("dream", id).getInt("version"))
        assertEquals(1, item("rest", "current").getInt("version"))
        assertEquals(0, InternalStateStore(context).inspectCategory(role, chat, "dream_understanding", null, 0).getJSONArray("items").length())
    }

    @Test fun fabricatedDreamSourceRejectsWholeWakingCandidate(): Unit = runBlocking {
        createDream()
        val f = readMaterial(chat, "rest", "current")
        rejected { submit(f, JSONObject().put("rest", rest("awake", 1))
            .put("dream_understanding", JSONArray().put(interpretation("material:dream:invented:1")))) }
        assertEquals("resting", item("rest", "current").getJSONObject("content").getString("state"))
    }

    @Test fun anotherAssistantCannotReadDreamAndOwnRequestHasNoDream(): Unit = runBlocking {
        val id = createDream()
        val other = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "另一个"))
        InternalStateStore(context).configure(other, true)
        val c = ChatHistory(title = "另一私聊", messages = emptyList(), characterCardId = other)
        ChatHistoryManager.getInstance(context).saveChatHistory(c)
        rejected { InternalStateStore(context).inspectCategory(role, c.id, "dream", id, 0) }
        val f = requireNotNull(InnerStructureContext.prepare(context, other, c.id, true, input = "你好").internalStateFrame)
        assertFalse(f.materialSources.values.any { it.contains("海上的书房") })
    }

    @Test fun groupCannotReadDreamOrSubmitPrivateRest(): Unit = runBlocking {
        val id = createDream()
        val group = com.ai.assistance.operit.data.preferences.CharacterGroupCardManager.getInstance(context)
            .createCharacterGroupCard(CharacterGroupCard("", "群", members = listOf(GroupMemberConfig(role))))
        val c = ChatHistory(title = "群聊", messages = emptyList(), characterGroupId = group)
        ChatHistoryManager.getInstance(context).saveChatHistory(c)
        rejected { InternalStateStore(context).inspectCategory(role, c.id, "dream", id, 0) }
        rejected { InternalStateStore(context).inspectCategory(role, c.id, "category_versions", "dream:$id", 0) }
        val s = InnerStructureContext.prepare(context, role, c.id, true, input = "群聊输入")
        assertFalse(s.state.contains("海上的书房"))
        rejected { submit(requireNotNull(s.internalStateFrame), JSONObject().put("rest", rest("awake", 1))) }
        assertEquals("resting", item("rest", "current").getJSONObject("content").getString("state"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    // A separate SDK sandbox gives this whole-app restore test fresh application classes,
    // including DataStore delegates and managers which retain Contexts across Robolectric
    // methods. Resetting Room alone allows an old manager to reopen another test's directory.
    @Config(sdk = [29], application = Application::class)
    @Test fun realFullSnapshotBackupRestoresDreamAndSubsequentNormalRead(): Unit = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val id = createDream()
            val foundationId = "foundation:drive:rest"
            suspend fun appraiseFoundation(value: Double) {
                val frame = readMaterial(second, "foundation", foundationId)
                submit(frame, JSONObject().put("foundation", JSONArray().put(JSONObject()
                    .put("id", foundationId).put("expected_version", frame.foundationVersions.getValue(foundationId))
                    .put("value", value).put("reason", "受控备份前后的明确重评")
                    .put("evidence", JSONArray().put(frame.eventIds.first())))))
            }
            appraiseFoundation(0.6)
            val original = item("dream", id).toString()
            SubjectLife(context).defer(role, chat, "restore-study", "study", "休息期间的一条批注")
            val input = SubjectMessageInbox(context).accept(role, chat, "restore-input", "重启后仍要保留的消息", emptyList())
            AssistantRoom(context, role).summaryAddress("园园")
            val arrange = readMaterial(second, "rest", "current")
            submit(arrange, JSONObject().put("rest", rest("resting", 1)
                .put("dream_plan", JSONObject().put("steps", 1))))
            val process = SubjectLife(context).next(role, chat, System.currentTimeMillis())!!
            ParticipatoryDreams(context).run(process, ParticipatoryDreams.Model { _, raw, _ -> JSONObject().put("actor", if (JSONObject(raw).has("subject_material")) "subject" else "environment").put("outcome", "continue").put("text", "梦中的纸船停在门边。").toString() })
            val processBefore = CompanionStore(context).activityRead(role, "dream_process", process.id)!!.toString()
            assertNotNull("source window must exist before export", ChatHistoryManager.getInstance(context).getChatMetadata(chat))
            val databasePath = context.getDatabasePath("app_database")
            val actualPath = requireNotNull(com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).openHelper.writableDatabase.path)
            assertEquals("Room must belong to this test application's storage", databasePath.canonicalPath, java.io.File(actualPath).canonicalPath)
            assertTrue("actual Room file must be present: $actualPath", databasePath.isFile)
            assertEquals("snapshot must include the actual Room directory", java.io.File(context.dataDir, "databases").canonicalFile, databasePath.parentFile!!.canonicalFile)
            // Normal dream preparation can advance valid time rules. Compare restore
            // against the exact export point, not an earlier pre-dream observation.
            val foundationBefore = InternalStateStore(context).read(role).getJSONObject("foundation_state").toString()
            val researchBoard = com.ai.assistance.operit.core.tasks.TaskBoard(context, "role:$role", false)
            val researchId = researchBoard.save(role, null, JSONObject().put("title", "备份中的研究进度"), setOf(role)).getString("id")
            repeat(90) { researchBoard.comment(researchId, role, "备份进度$it") }
            val readingRoom = ReadingRoom(context, role)
            val sourceId = readingRoom.saveSource(null, "备份中的方向", "topic", "research backup", 24, true).getString("id")
            readingRoom.progress(sourceId, "备份前第一版"); readingRoom.progress(sourceId, "备份前第二版")
            val researchBefore = researchBoard.get(researchId).toString()
            val sourceBefore = readingRoom.versions(sourceId, "source").toString()
            val zip = RawSnapshotBackupManager.exportToBackupDir(context)
            assertTrue(zip.length() > 0)
            val window = InternalStateStore(context).openEstablishedWindow(role)
            // Check exported facts, not only the ZIP size. No writes to either database.
            java.util.zip.ZipFile(zip).use { archive ->
                val entry = requireNotNull(archive.getEntry("payload/databases/app_database")) {
                    "Room file missing from export: path=$actualPath; entries=" + archive.entries().asSequence().map { it.name }.toList()
                }
                val copy = java.io.File(context.cacheDir, "verify-exported-chat.sqlite")
                archive.getInputStream(entry).use { input -> copy.outputStream().use { input.copyTo(it) } }
                android.database.sqlite.SQLiteDatabase.openDatabase(copy.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT id FROM chats WHERE id = ?", arrayOf(chat)).use { rows ->
                        assertTrue("exported database must contain the source window", rows.moveToFirst())
                    }
                }
                copy.delete()
            }
            val f = readMaterial(second, "rest", "current")
            submit(f, JSONObject().put("rest", rest("awake", 2)))
            appraiseFoundation(0.2)
            researchBoard.comment(researchId, role, "备份后新内容")
            readingRoom.progress(sourceId, "备份后第三版")
            RawSnapshotBackupManager.restoreFromBackupUri(context, Uri.fromFile(zip))
            // The existing restore UI requires an application restart. Simulate only that
            // singleton lifetime boundary; do not edit any persisted subject or chat data.
            ChatHistoryManager::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
            assertNotNull("restored Room database must contain the source window", ChatHistoryManager.getInstance(context).getChatMetadata(chat))
            // This backup predates the user's one-time opening. The local opening receipt
            // must keep its exact deadline instead of silently creating another 48 hours.
            val restoredWindow = InternalStateStore(context).openEstablishedWindow(role)
            assertEquals(window.getLong("opened_at"), restoredWindow.getLong("opened_at"))
            assertEquals(window.getLong("closes_at"), restoredWindow.getLong("closes_at"))
            assertEquals(foundationBefore, InternalStateStore(context).read(role).getJSONObject("foundation_state").toString())
            assertEquals(researchBefore, com.ai.assistance.operit.core.tasks.TaskBoard(context, "role:$role", false).get(researchId).toString())
            assertEquals(sourceBefore, ReadingRoom(context, role).versions(sourceId, "source").toString())
            assertEquals(91L, researchBoard.get(researchId).getLong("history_total"))
            val foundationHistory = InternalStateStore(context).inspectCategory(role, second, "foundation_history", foundationId, 0)
            assertEquals(1, foundationHistory.getJSONArray("items").length())
            assertEquals(original, item("dream", id).toString())
            assertEquals("resting", item("rest", "current").getJSONObject("content").getString("state"))
            assertEquals("休息期间的一条批注", CompanionStore(context).activityRead(role, "life_event", "restore-study")!!.getString("text"))
            assertEquals(input.getLong("timestamp"), SubjectMessageInbox(context).read(role, "restore-input").getLong("timestamp"))
            assertEquals("园园", AssistantRoom(context, role).read().getString("summary_user_address"))
            assertEquals(processBefore, CompanionStore(context).activityRead(role, "dream_process", process.id)!!.toString())
            assertEquals("梦中的纸船停在门边。", CompanionStore(context).activityRead(role, "dream_step", "${process.id}:1")!!.getString("text"))
            // The extra foundation appraisals are real competing material in the same 2048
            // token budget. Recovery must not force every saved item into the first request.
            // Verify the normal next-turn tool/continuation path really delivers this exact
            // restored dream, not merely that an archive inspection can find its database row.
            val resumed = readMaterial(second, "dream", id)
            assertTrue(resumed.materialSources.values.any {
                val source = JSONObject(it)
                source.optString("type") == "dream_not_reality" &&
                    source.optJSONObject("locator")?.optString("id") == id && it.contains("海上的书房")
            })
        } finally { Dispatchers.resetMain() }
    }

    @Test fun manyDreamsStayPagedAndHotSnapshotContainsOnlyLatestCommit(): Unit = runBlocking {
        val first = createDream()
        repeat(10) {
            val f = requireNotNull(request().internalStateFrame)
            submit(f, JSONObject().put("dream", JSONObject().put("title", "第${it}段梦")
                .put("content", "想象的风景$it").put("sources", JSONArray())))
        }
        val store = InternalStateStore(context)
        val one = store.inspectCategory(role, chat, "dream", null, 0)
        val two = store.inspectCategory(role, second, "dream", null, one.getInt("next_offset"))
        assertEquals(8, one.getJSONArray("items").length())
        assertEquals(3, two.getJSONArray("items").length())
        assertEquals(first, item("dream", first).getString("id"))
        assertEquals(1, store.read(role).getJSONObject("category_commit").getJSONArray("rows").length())
        val f = requireNotNull(request().internalStateFrame)
        assertTrue(f.materialSources.size <= 24)
        assertTrue(SubjectRestDreams.materials(store.read(role)).size <= 24)
    }
}
