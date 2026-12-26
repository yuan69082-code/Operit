package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Technical lifecycle indexes in the existing archive. Rest remains authoritative in the
 * report journal. No model call or psychological change occurs on read. */
internal class SubjectLife(private val context: Context) {
    class Deferred : Exception("触发已可靠暂存，尚未执行主体判断")
    private val store = CompanionStore(context)
    fun rest(role: String): JSONObject? = if (!InternalStateStore(context).enabled(role) ||
        com.ai.assistance.operit.core.engine.EngineWindow.associated(context, role)) null else
        CategoryEvents.row(store.readPrivateCategories(role), "rest", "current")

    fun buffer(role: String, chat: String, id: String, source: String, text: String): JSONObject {
        val prior = store.activityRead(role, "life_event", id)
        if (prior != null) {
            check(prior.getString("source_chat") == chat && prior.getString("source") == source && prior.getString("text") == text)
            return prior
        }
        val parent = if (source == "user_wake_request") "user_request"
            else if (source != "user_message" && PrivateTime(context).occupied(role)) "pending"
            else if (SubjectRestPolicy.admission(rest(role)?.getJSONObject("content"), source, System.currentTimeMillis()) in setOf("judge", "wake")) "interrupt" else "pending"
        return store.activityWrite(role, "life_event", id, parent) { old ->
            if (old != null) {
                check(old.getString("source_chat") == chat && old.getString("source") == source && old.getString("text") == text) {
                    "同一事件标识不能替换原始内容"
                }
                old
            } else JSONObject().put("storage_kind", "life_event").put("id", id).put("owner", role)
                .put("source_chat", chat).put("source", source).put("text", text).put("at", System.currentTimeMillis())
                .put("version", 1).put("status", "pending").put("parent", parent)
        }
    }

    fun defer(role: String, chat: String, id: String, source: String, text: String): Boolean {
        // Pausing automation must not strand newly submitted ordinary messages behind its dispatcher.
        if (source == "user_message" && !AutonomousRuntimeControl(context).allowed()) return false
        if (source !in setOf("user_message", "user_wake_request") && PrivateTime(context).occupied(role)) {
            buffer(role, chat, id, source, text)
            return true
        }
        val record = rest(role) ?: return false
        val content = record.getJSONObject("content")
        if (content.getString("state") != "resting") return false
        if (source == "internal" && !content.optBoolean("defer_internal", true)) return false
        buffer(role, chat, id, source, text)
        return true // One dispatcher owns the subsequent admission, including already-due sleep.
    }

    suspend fun requestWake(role: String, chat: String): JSONObject {
        check(!InternalStateStore(context).requireRecipient(role, chat))
        check(rest(role)?.getJSONObject("content")?.optString("state") == "resting")
        check(busy(role) == null || busy(role) == "梦境活动") { "正在处理本次活动，请等本轮结束" }
        val existing = store.activityPage(role, "life_event", "user_request", 0).firstOrNull {
            it.optString("source") == "user_wake_request" && it.optString("status") == "pending"
        }
        if (existing != null) return existing
        return buffer(role, chat, "wake-request:${java.util.UUID.randomUUID()}", "user_wake_request",
            "用户在首页明确请求醒来或恢复续接。先核对已完成表达和真实结果，再决定如何回应；不是系统自动判定已醒。")
    }

    fun page(role: String, kind: String, offset: Int, id: String? = null): JSONObject {
        SubjectContracts.queryId(kind, id)
        require(kind in setOf("life_event", "life_activity", "dream_process", "dream_step") && offset >= 0)
        // Waking reviews commit to the state journal. A direct archive lookup may
        // precede the next ordinary chat, which normally materializes that journal.
        if (kind == "dream_process") store.readPrivateCategories(role)
        if (id != null && kind != "dream_step") return JSONObject().put("item", store.activityRead(role, kind, id)?.let {
            if (kind == "dream_process") DreamProjection.subjectRecord(it) else it
        } ?: JSONObject.NULL)
        val rows = store.activityPage(role, kind, if (kind == "dream_step") requireNotNull(id) else if (kind in setOf("life_event", "dream_process")) null else "pending", offset)
        // The list is an index, not eight copies of saved dream material. Full content remains
        // available by process ID; browsing the dream list must not inflate model context.
        val items = rows.take(8).map { row ->
            if (kind == "dream_process") DreamProjection.subjectRecord(row).apply {
                remove("ingredients")
                put("materials_available", row.has("ingredients"))
            } else if (kind == "dream_step") DreamProjection.subjectRecord(row) else row
        }
        return JSONObject().put("items", JSONArray(items)).put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
            .apply { if (kind == "dream_process") put("index_only", true) }
    }

    fun acknowledge(role: String, ids: List<String>) {
        // One acknowledgement has one receipt. A later invalid ID must not leave
        // earlier events marked as handled, and a repeat preserves the first time.
        store.activityTransaction(role) { archive ->
            val now = System.currentTimeMillis()
            ids.forEach { id -> archive.activityWrite("life_event", id, "handled") { old ->
                val row = requireNotNull(old) { "暂存事件不存在，请用 events 核对编号" }
                if (row.optString("status") == "handled") row
                else row.put("status", "handled").put("handled_at", now).put("parent", "handled")
            } }
        }
    }

    fun inputCompleted(role: String, id: String) {
        if (store.activityRead(role, "life_event", "input:$id") != null) acknowledge(role, listOf("input:$id"))
    }

    fun checkpoint(ref: ActivityNotes.Ref, event: String, phase: String, exploration: Boolean = false,
                   toolsUsed: Int? = null, interruption: String? = null) {
        store.activityTransaction(ref.role) { archive ->
            val row = archive.categoryRow("life_activity", ref.id) ?: JSONObject().put("id", ref.id)
                .put("owner", ref.role).put("source_chat", ref.chat).put("event", event)
                .put("exploration", exploration).put("at", System.currentTimeMillis())
            ActivityCheckpoint.requireWindow(row, ref.role, ref.chat)
            ActivityCheckpoint.transition(row, phase, toolsUsed, interruption, System.currentTimeMillis())
            archive.activityWrite("life_activity", ref.id, row.getString("parent")) { row }
        }
    }
    fun isExploration(role: String, activity: String?) = activity != null &&
        store.activityRead(role, "life_activity", activity)?.optBoolean("exploration") == true
    fun toolsUsed(role: String, activity: String?) = activity?.let { store.activityRead(role, "life_activity", it)?.optInt("tools_used") } ?: 0

    suspend fun recordRequest(ref: ActivityNotes.Ref, frame: InternalStateFrame, round: Int) {
        AutonomousJournal.progress(context, ref.chat, "模型请求第${round}轮，等待响应")
        if (store.activityRead(ref.role, "life_activity", ref.id) == null) return
        val key = "request:${frame.id}:$round"
        ActivityNotes.part(context, ref, key, "request", JSONObject().put("frame_id", frame.id)
            .put("state_version", frame.stateVersion).put("semantic_revision", frame.revision)
            .put("round", round).put("material", frame.materialText)
            .put("source_ids", JSONArray(frame.materialSources.keys.toList())).put("status", "response_started"))
        store.activityTransaction(ref.role) { archive ->
            val row = requireNotNull(archive.categoryRow("life_activity", ref.id))
            ActivityCheckpoint.requireWindow(row, frame.roleId, frame.chatId)
            archive.activityWrite("life_activity", ref.id, row.getString("parent")) { old ->
                requireNotNull(old).put("last_request_part", key)
                    .put("last_frame_id", frame.id).put("last_round", round).put("state_version", frame.stateVersion)
            }
        }
    }

    fun chooseActivity(role: String, id: String, choice: String, note: String,
                       details: JSONObject = JSONObject(), chat: String? = null): JSONObject {
        fun existing(record: JSONObject?) = requireNotNull(record) {
            "原活动不存在，未保存本次决定。请用 companion_life activities 按原活动 ID 核对记录。"
        }
        val row = existing(store.activityRead(role, "life_activity", id))
        if (chat != null) ActivityCheckpoint.requireWindow(row, role, chat)
        val version = row.getInt("version")
        if (details.has("expected_version")) require(
            SubjectContracts.integer(details, "expected_version", "details.expected_version") == version
        ) { "活动进度已变化，请读取后再决定" }
        ActivityCheckpoint.decide(row, choice, note, details, System.currentTimeMillis())
        return synchronized(PrivateTime::class.java) {
            val time = PrivateTime(context)
            val progress = time.activityProgress(role, id, choice, note)
            // Keep the original version across the lock wait. A competing end or a
            // failed checkpoint must leave neither a working slot nor a recovery ticket.
            val saved = store.activityTransaction(role) { archive ->
                val current = existing(archive.categoryRow("life_activity", id))
                check(current.getInt("version") == version) { "活动进度已变化，请读取后再决定" }
                if (progress != null) time.saveProgress(archive, role, progress, activity = id)
                archive.activityWrite("life_activity", id, row.getString("parent")) { row }
            }
            if (progress != null) time.progressSaved(role, progress.getString("date"))
            saved
        }
    }

    data class Work(val role: String, val chat: String, val id: String, val text: String, val activity: String? = null, val dream: Boolean = false,
        val input: JSONObject? = null, val question: DreamSeries.Question? = null, val dreamVersion: Int? = null)

    fun next(role: String, chat: String, now: Long): Work? {
        // Preserve the existing external-engine window's ownership. Dormant local
        // arrangements must not create a second model runner after that binding.
        if (com.ai.assistance.operit.core.engine.EngineWindow.associated(context, role)) return null
        if (!InternalStateStore(context).enabled(role)) return com.ai.assistance.operit.core.memory.DailyMemoryReview(context).next(role, chat, now)
            ?: com.ai.assistance.operit.core.memory.DailyMemoryThreads(context).next(role, chat, now)
            ?: com.ai.assistance.operit.core.memory.DailyMemoryMaintenance(context).next(role, chat, now)
        val r = rest(role)
        val c = r?.getJSONObject("content")
        if (c?.optString("state") == "resting") {
            // Recover an interruption between the two durable writes without replaying a scene.
            val sleepingId = c.optString("session_id")
            val series = DreamSeries(context)
            val state = series.read(role, sleepingId)
            val number = DreamSeries.number(state)
            val activeId = DreamSeries.processId(sleepingId, number)
            val process = store.activityRead(role, "dream_process", activeId)
            // A mirrored rest may arrive before its dream snapshot. Don't start a new
            // dream or ask the same wake question on the secondary device in that gap.
            if (!ownsRest(state, process) { com.ai.assistance.operit.data.sync.CloudChatSync.get(context).runsSharedWork(role) }) {
                return nextInterrupt(role, chat, r, now)
            }
            val ending = process?.optString("end_reason")
            if (process?.optBoolean("replica_only") != true && sleepingId.isNotBlank() && ending != null && ending in DreamResponse.awakenings) {
                SleepWakeDecision(context).fromDream(role, chat, sleepingId, ending)
                return null
            }
            PrivateTime(context).next(role, chat, now, invitationsOnly = true) { id, text -> claim(role, chat, id, text) }?.let { return it }
            val session = c.optString("session_id", "legacy-${r.getInt("version")}")
            if (SubjectRestPolicy.due(c, now)) {
                val phase = SleepWakeDecision(context).question(role, chat, r, now) ?: return null
                val dreamResult = process?.takeIf { it.optString("status") == "completed" &&
                    it.optString("rest_session") == sleepingId && it.optInt("next_step") > 0 }
                    ?.let { DreamContinuation.outcome(it) }.orEmpty()
                return claim(role, chat, "wake:$session:${r.getInt("version")}:$phase",
                    dreamResult + if (phase == "duration") "你要延长多久？请用companion_schedule action=extend_sleep、minutes填写延长分钟数；系统会保存新的结束时间。两分钟不回复则按用户设置醒来。"
                    else "你先前安排的休息时间到了，要不要醒来？同意请用companion_schedule action=wake，系统直接更新醒来状态，无需另交rest报告。想延长请用action=request_extension，工具会问你延长多久，再用action=extend_sleep和minutes回答。未选择延长或两分钟未回复则系统自动醒来。这里是到点询问，不是新现实经历。暂存事件可用companion_life events读取。")
                    ?: nextInterrupt(role, chat, r, now)
            }
            nextInterrupt(role, chat, r, now)?.let { return it }
            // Look up this sleep directly: an old ready/retrying dream cannot take its slot.
            if (process != null) {
                claimDreamResume(role, chat, c, now, process)?.let { return it }
                return series.reserve(role, chat, c, process, state, now)
            }
            fun startDream(plan: JSONObject) = store.syncLocked(SubjectStateBoundary.scope(role, "internal-state")) {
                // Recheck the rest journal under the role lock, before opening the archive transaction.
                val current = rest(role) ?: return@syncLocked null
                if (current.getInt("version") != r.getInt("version") ||
                    current.getJSONObject("content").optString("session_id") != sleepingId) return@syncLocked null
                claim(role, chat, activeId, plan.toString(), dreamRest = current)
            }
            if (number > 1) {
                if (!DreamSeries.hasTime(c, now)) return null
                return startDream(DreamSeries.plan(requireNotNull(state), session))
            }
            if (c.has("dream_plan")) return startDream(c.getJSONObject("dream_plan"))
            else if (c.optString("mode") == "sleep" && DreamNightPreset(context).requiresDream(role, c.getLong("started_at"), now)) {
                // A user-enabled one-shot dream joins the same session claim and runner.
                // Due wake/interrupts above still win; no extra dispatcher or retry loop.
                return startDream(JSONObject().put("steps", 6).put("theme_mode", "random"))
            }
            return null
        }
        val input = SubjectMessageInbox(context).next(role)
        if (input != null) return Work(role, input.getString("source_chat"), "input:${input.getString("id")}", input.getString("text"), input = input)
        DreamRecall(context).pending(role, r)?.let { recall ->
            val suffix = if (recall.optInt("episode", 1) == 1) "" else ":part" + recall.getInt("episode")
            claim(role, chat, "wake-dream:${recall.getString("rest_session")}$suffix" + (if (recall.has("page_start")) ":${recall.getInt("page_start")}" else ""),
                "你已醒来。本轮可能浮现一场或多场梦的片段，按各自来源分辨，可自然感受它们，并自行决定是否影响眼下的选择或更新内在理解。醒来的梦不是新的现实经历。")?.let { return it }
        }
        val ready = mutableListOf<JSONObject>()
        var readyOffset = 0
        while (ready.size < 9) {
            val page = store.activityPage(role, "life_activity", "ready", readyOffset)
            ready += page.take(8).filter { it.optString("source_chat") == chat }
            if (page.size <= 8) break
            readyOffset += 8
        }
        for (activity in ready) {
            val activityId = activity.getString("id")
            val ticket = "resume:$activityId:${activity.getInt("version")}"
            val slot = PrivateTime(context).slot(role, ticket)?.second ?: continue
            val latest = PrivateTimePolicy.latestActivity(slot)
            if (now in slot.getLong("start") until slot.getLong("end") && slot.optString("status") == "working" &&
                (latest == null || latest == activityId) && com.ai.assistance.operit.data.sync.CloudChatSync.get(context).runsSharedWork(role))
                return claim(role, chat, ticket,
                    "按刚才明确选择继续原时间表活动，先按本次活动ID核对life_activity与activity_part/action回执，不能重放已完成步骤；原时段结束即暂停。",
                    activityId, wander = slot.optString("activity") == "wander")
        }
        PrivateTime(context).next(role, chat, now) { id, text -> claim(role, chat, id, text) }?.let { return it }
        ReplyPrediction(context).next(role, chat, now)?.let { return it }
        if (PrivateTime(context).occupied(role, now)) return null
        AppRestart.pending(context, role, chat, now)?.let { return it }
        try {
            SurpriseNotices.next(context, role, chat, now)?.let { return it }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            com.ai.assistance.operit.util.AppLogger.w("SubjectLife", "Surprise reminders unavailable: " + e.javaClass.simpleName)
        }
        // A freed slot can still have deferred events. Leave today's invitation unclaimed
        // until those events have been offered, without waiting behind the memory backlog.
        val events = store.activityQueuePage(role, "life_event", listOf("interrupt", "pending", "user_request")).take(8)
        if (events.isEmpty()) {
            PrivateTime(context).dailyPlan(role, now) { id, text -> claim(role, chat, id, text) }?.let { return it }
        }
        // A removed or moved reservation cannot turn into an unrestricted wake.
        val resume = ready.firstOrNull { activity ->
            PrivateTime(context).activityTrigger(role, activity.getString("id"))?.startsWith("free:") != true
        }
        if (resume != null) return claim(role, chat, "resume:${resume.getString("id")}:${resume.getInt("version")}",
            "续接同一活动。已执行的工具与回执必须先核对，未知结果不能盲目重放。原方向与新的决定保存在life_activity原记录；未进入本轮预算时须按ID读取，不假定已读。\n" +
                "可用companion_internal_state get section=action或activity_part按需读取已保存步骤。活动ID：${resume.getString("id")}；最后已提供的请求：${resume.optString("last_request_part", "尚未取得响应")}。本次先核对原材料、原随记和回执后选择接续点；不是把旧请求从头再执行。", resume.getString("id"))
        com.ai.assistance.operit.core.memory.DailyMemoryReview(context).next(role, chat, now)?.let { return it }
        com.ai.assistance.operit.core.memory.DailyMemoryThreads(context).next(role, chat, now)?.let { return it }
        com.ai.assistance.operit.core.memory.DailyMemoryMaintenance(context).next(role, chat, now)?.let { return it }
        c?.optString("awake_consolidation")?.takeIf { it.isNotBlank() }?.let { scope ->
            claim(role, chat, "awake-review:${c.optString("previous_rest")}",
                "旧休息安排中的整理范围仍保留：$scope。现在已醒，可用free_status的回顾整理菜单选择如何处理；不会在梦中执行整理。")?.let { return it }
        }
        val first = events.firstOrNull() ?: return null
        return claim(role, chat, "event:${first.getString("id")}", "醒后待处理材料（不是新发生），本次索引：" +
            JSONArray(events.map { JSONObject().put("id", it.getString("id")).put("source", it.getString("source")) }) +
            "\n正文按统一材料预算提供；不足时用companion_life events按ID或分页读取原文。实际处理后才ack；保存过的表达或操作不能重复执行。",
            events = events)
    }

    private fun admittedInterrupt(role: String, r: JSONObject, now: Long): JSONObject? {
        val c = r.getJSONObject("content")
        val alreadyJudged = store.activityRead(role, "life_run", "interrupt:${c.optString("session_id")}:${r.getInt("version")}") != null
        val rows = store.activityPage(role, "life_event", "user_request", 0) + store.activityPage(role, "life_event", "interrupt", 0)
        return rows.firstOrNull { it.getString("source") == "user_wake_request" ||
            (!alreadyJudged && !PrivateTime(context).occupied(role, now) && SubjectRestPolicy.admission(c, it.getString("source"), now) in setOf("judge", "wake")) }
    }

    fun shouldPauseDream(role: String, now: Long): Boolean {
        val r = rest(role) ?: return true
        val c = r.getJSONObject("content")
        return c.optString("state") != "resting" || SubjectRestPolicy.due(c, now) || admittedInterrupt(role, r, now) != null
    }

    fun dreamStopReason(role: String, session: String, now: Long): String? {
        val r = rest(role) ?: return "sleep_ended"
        val c = r.getJSONObject("content")
        return when {
            c.optString("state") != "resting" -> "sleep_ended"
            c.optString("session_id") != session -> "sleep_replaced"
            SubjectRestPolicy.due(c, now) -> "sleep_time_reached"
            admittedInterrupt(role, r, now) != null -> "wake_interrupt"
            else -> null
        }
    }

    private fun claimDreamResume(role: String, chat: String, rest: JSONObject, now: Long, row: JSONObject): Work? {
        val id = row.getString("id")
        fun eligible(p: JSONObject) = DreamContinuation.sameSleep(p, rest) &&
            (p.optString("status") == "resume_authorized" || DreamContinuation.retryDue(p, rest, now))
        if (!eligible(row)) return null
        var claimed = false
        val process = store.activityWrite(role, "dream_process", id, "pending") { old ->
            requireNotNull(old).apply {
                if (eligible(this)) {
                    claimed = true
                    DreamContinuation.markClaimed(this, now)
                }
            }
        }
        return if (claimed) Work(role, chat, id, process.getJSONObject("plan").toString(), dream = true,
            dreamVersion = process.getInt("version")) else null
    }

    private fun nextInterrupt(role: String, chat: String, r: JSONObject, now: Long): Work? {
        val c = r.getJSONObject("content")
        val selected = admittedInterrupt(role, r, now) ?: return null
        // A subject-selected source admits one bounded judgement for this rest version.
        // A new rest decision may change the conditions; rereads never restart the old judgement.
        val key = if (selected.getString("source") == "user_wake_request") selected.getString("id") else
            "interrupt:${c.optString("session_id")}:${r.getInt("version")}"
        return claim(role, chat, key,
            "休息期间你已选择关注的来源或用户明确的唤醒请求到达。是否醒来、简短处理或继续休息由你决定；这不表示自动提高普通消息的重要性。来源：${selected.getString("source")}；事件ID：${selected.getString("id")}。" +
                "原文在本轮材料中，若未选入，用companion_life events及id取回后再判断。", events = listOf(selected))
    }

    private fun InternalStateArchive.stageEvents(role: String, id: String, prior: JSONObject?, events: List<JSONObject>): Boolean {
        // A legacy receipt proves only its own event ID, never a later arrival or an entire rest version.
        val first = events.first()
        val head = first.getString("id")
        val orphans = if (prior != null) {
            if (prior.optString("owner") != role || (id != "event:$head" &&
                !(id == head && first.optString("source") == "user_wake_request"))) return false
            listOf(first)
        } else events.filter { event ->
            // Waking up changes the ticket key. Do not include an already claimed wake request in a new batch.
            event.optString("source") == "user_wake_request" && id != event.getString("id") &&
                categoryRow("life_run", event.getString("id"))?.optString("owner") == role
        }
        val batch = orphans.ifEmpty { events }
        // Validate every row before changing any. A concurrent ack must not be rolled back into the queue.
        for (event in batch) {
            val current = categoryRow("life_event", event.getString("id")) ?: return false
            if (current.optString("owner") != role || current.optString("status") != "pending" ||
                current.getString("parent") != event.getString("parent") ||
                current.getInt("version") != event.getInt("version")) return false
        }
        for (event in batch) activityWrite("life_event", event.getString("id"), "offered") {
            // Retain the existing unacknowledged materials rotation even if the call never starts.
            requireNotNull(it).put("parent", "offered").put("status", "claimed_not_acknowledged")
        }
        // Rebuild the prompt from the remaining queue on the next pass.
        return orphans.isEmpty()
    }

    private fun claim(role: String, chat: String, id: String, text: String, activity: String? = null,
                      dreamRest: JSONObject? = null, wander: Boolean = false, events: List<JSONObject> = emptyList()): Work? {
        return store.activityTransaction(role) { archive ->
            val prior = archive.categoryRow("life_run", id)
            if (events.isNotEmpty() && !archive.stageEvents(role, id, prior, events)) return@activityTransaction null
            if (dreamRest != null) {
                val sleep = dreamRest.getJSONObject("content")
                val session = sleep.getString("session_id")
                val series = archive.categoryRow("life_run", "dream-series:$session")
                if (series?.optBoolean("replica_only") == true || series?.optBoolean("declined") == true ||
                    DreamSeries.processId(session, DreamSeries.number(series)) != id ||
                    archive.categoryRow("dream_process", id) != null) return@activityTransaction null
                // Older versions could die between the ticket and the first process write.
                if (prior != null && prior.optBoolean("dream") && prior.optString("owner") == role &&
                    !prior.optBoolean("replica_only") && prior.optString("status") == "claimed") {
                    archive.activityWrite("dream_process", id, "pending") {
                        DreamContinuation.recreated(DreamContinuation.initial(prior, dreamRest), sleep, System.currentTimeMillis())
                    }
                }
            }
            if (prior != null) return@activityTransaction null
            if (activity != null) {
                // A crash between taking the continuation ticket and starting the
                // provider must leave a recoverable running checkpoint, not a stuck ready ticket.
                val row = requireNotNull(archive.categoryRow("life_activity", activity))
                ActivityCheckpoint.requireWindow(row, role, chat)
                if (row.getString("phase") != "ready" || id != "resume:$activity:${row.getInt("version")}")
                    return@activityTransaction null
                archive.activityWrite("life_activity", activity, "executing") {
                    // Only a newly claimed explicit continuation can renew a spent ordinary allowance.
                    // Partial budgets carry over. Wander is metered by slot across all continuations.
                    if (!wander && row.optString("choice") == "continue" &&
                        row.optInt("tools_used") == CompanionToolBudget.ORDINARY_LIMIT) row.put("tools_used", 0)
                    ActivityCheckpoint.transition(row, "executing", null, null, System.currentTimeMillis())
                }
            }
            val run = archive.activityWrite("life_run", id, "technical") {
                JSONObject().put("id", id).put("parent", "technical").put("owner", role).put("source_chat", chat).put("at", System.currentTimeMillis())
                    .put("status", "claimed").put("text", text).put("activity", activity ?: JSONObject.NULL).put("dream", dreamRest != null)
            }
            val process = dreamRest?.let { rest ->
                archive.activityWrite("dream_process", id, "pending") { DreamContinuation.initial(run, rest) }
            }
            Work(role, chat, id, text, activity, dreamRest != null, dreamVersion = process?.getInt("version"))
        }
    }
    fun finish(work: Work, outcome: String) {
        if (work.input != null || work.question != null) return
        // The request receipt owns notice delivery. It has no life_run row to close.
        if (work.id.startsWith(SurpriseNotices.PREFIX)) return
        if (work.id.startsWith(AppRestart.PREFIX)) {
            // Only cancellation before submission leaves this event available for dispatch.
            if (outcome != "interrupted") AppRestart.consume(context, work.id)
            return
        }
        if (work.activity != null && outcome != "completed" &&
            store.activityRead(work.role, "life_activity", work.activity)?.optString("phase") == "executing") {
            checkpoint(ActivityNotes.Ref(work.role, work.chat, work.activity), work.text, "paused",
                interruption = "dispatch_$outcome")
        }
        if (work.id.startsWith(com.ai.assistance.operit.core.memory.DailyMemoryThreads.PREFIX)) {
            com.ai.assistance.operit.core.memory.DailyMemoryThreads(context).finish(work.role,work.id)
            return
        }
        if (work.id.startsWith(com.ai.assistance.operit.core.memory.DailyMemoryMaintenance.PREFIX)) {
            com.ai.assistance.operit.core.memory.DailyMemoryMaintenance(context).finish(work.role, work.id, outcome)
            return
        }
        if (work.id.startsWith(com.ai.assistance.operit.core.memory.DailyMemoryReview.PREFIX)) {
            com.ai.assistance.operit.core.memory.DailyMemoryReview(context).finish(work.role, work.id, outcome)
            return
        }
        SleepWakeDecision(context).finish(work, outcome)
        if (work.id.startsWith("prediction:")) {
            ReplyPrediction(context).finish(work.role, work.id.removePrefix("prediction:"), interrupted = true)
            return
        }
        store.activityTransaction(work.role) { archive ->
            val now = System.currentTimeMillis()
            if (work.dream && outcome != "completed") {
                // Cancellation or setup failure before the runner starts has no automatic retry receipt.
                val process = archive.categoryRow("dream_process", work.id)
                if (process?.optString("status") == "resume_claimed") {
                    if (process.getInt("version") != work.dreamVersion || process.optBoolean("replica_only")) return@activityTransaction
                    archive.activityWrite("dream_process", work.id, "pending") {
                        process.put("status", if (outcome == "failed") "failed" else "interrupted")
                            .put("end_reason", if (outcome == "failed") "model_error" else "interrupted").put("stopped_at", now)
                    }
                }
            }
            archive.activityWrite("life_run", work.id, "technical") { requireNotNull(it).put("status", outcome).put("finished_at", now) }
        }
    }
    fun dreamChoice(role: String, id: String, choice: String, note: String): JSONObject {
        require(choice in setOf("resume", "retry_step", "end") && note.isNotBlank())
        val prior = SubjectContracts.dreamProcess(store.activityRead(role, "dream_process", id))
        check(!prior.optBoolean("replica_only")) { "这场梦只能在原手机上操作" }
        check(prior.getString("status") in DreamContinuation.paused) { "只有暂停的梦可以继续；不能重复已完成或正在运行的梦" }
        check(choice == "end" || DreamContinuation.canResume(prior, rest(role)?.getJSONObject("content"), System.currentTimeMillis()) &&
            DreamSeries(context).latest(role, prior.getString("rest_session")) == id) {
            "这场梦所属的睡眠已结束；保留原片段，不带入下一次睡眠"
        }
        return DreamProjection.subjectRecord(store.activityWrite(role, "dream_process", id, if (choice == "end") "pending" else "ready") {
            val current = requireNotNull(it)
            check(current.getInt("version") == prior.getInt("version")) { "梦境进度已变化，请刷新" }
            current.put("status", if (choice == "end") "ended" else "resume_authorized")
                .put("parent", if (choice == "end") "pending" else "ready")
                .put("continuation_decision", note).put("decided_at", System.currentTimeMillis())
                .apply {
                    remove("next_retry_at")
                    if (choice == "end") put("end_reason", "user_ended")
                }
        })
    }
    fun recover(role: String) {
        var processOffset = 0
        while (true) {
            val more = store.syncLocked(SubjectStateBoundary.scope(role, "internal-state")) {
                val rows = store.activityPage(role, "dream_process", "pending", processOffset)
                val pending = rows.take(8).filter { !it.optBoolean("replica_only") && it.optString("status") in setOf("running", "resume_claimed") }
                // rest() replays the journal via a separate handle to the same SQLite file.
                // Read it under the role lock, before activityWrite starts its transaction.
                val sleep = if (pending.any { it.optInt("retry_count") < DreamContinuation.MAX_RETRIES })
                    rest(role)?.getJSONObject("content") else null
                pending.forEach { row ->
                    store.activityWrite(role, "dream_process", row.getString("id"), "pending") {
                        DreamContinuation.recreated(requireNotNull(it), sleep, System.currentTimeMillis())
                    }
                }
                rows.size > 8
            }
            if (!more) break
            processOffset += 8
        }
        while (true) {
            val batch = store.activityPage(role, "life_activity", "executing", 0)
            if (batch.isEmpty()) break
            for (row in batch) checkpoint(ActivityNotes.Ref(role, row.getString("source_chat"), row.getString("id")),
                row.getString("event"), "paused", interruption = "process_recreated")
        }
        var offset = 0
        while (true) {
            val rows = SubjectMessageInbox(context).page(role, offset)
            rows.take(8).filter { it.optString("status") in setOf("sending", "saved") }.forEach {
                SubjectMessageInbox(context).finish(role, it.getString("id"), "unknown")
            }
            if (rows.size <= 8) break
            offset += 8
        }
    }
    fun materials(role: String, chat: String? = null): List<JSONObject> {
        // Both queues use the same cursor; reading it must not parse the entire
        // event/experience history once per kind before request preparation starts.
        val cursor = InternalStateStore(context).readRestMaterials(role).optLong("material_query_cursor")
        return listOf("life_event", "life_activity").flatMap { kind ->
            val parents = if (kind == "life_event") listOf("pending", "interrupt", "offered", "user_request") else listOf("pending", "ready")
            val count = parents.sumOf { store.activityCount(role, kind, it) }
            val offset = (cursor % ((count + 2) / 3).coerceAtLeast(1) * 3).toInt()
            val rows = store.activityQueuePage(role, kind, parents, offset)
            if (kind == "life_event" || chat == null) rows.take(3).map { material(kind, it) }
            else {
                val current = ActivityNotes.current(chat)?.takeIf { it.role == role }?.let {
                    store.activityRead(role, kind, it.id)?.takeIf { row -> row.has("resumed_at") }
                }
                (listOfNotNull(current) + rows).filter { it.optString("source_chat") == chat }
                    .distinctBy { it.getString("id") }.take(3).map { row ->
                        val summary = ActivityCheckpoint.summary(row) { store.activityRead(role, "action", it) }
                        material(kind, row, summary.toString())
                    }
            }
        }
    }

    companion object {
        fun ownsRest(state: JSONObject?, process: JSONObject?, sharedOwner: () -> Boolean): Boolean {
            if (process?.optBoolean("replica_only") == true || state?.optBoolean("replica_only") == true) return false
            return process != null || state != null || sharedOwner()
        }

        fun acknowledgementIds(details: JSONObject): List<String> {
            val values = SubjectContracts.array(details, "ids", "details.ids")
            SubjectContracts.expect(values.length() > 0, "details.ids", "EMPTY_BATCH", "请填1至64个本轮实际处理过的事件ID")
            return SubjectContracts.strings(values, 64, "details.ids")
        }

        fun failure(context: Context, role: String): String? = CompanionStore(context)
            .activityRead(role, "runtime_failure", "latest")?.takeUnless { it.optBoolean("acknowledged") }?.optString("summary")
        fun failureRecord(context: Context, role: String): JSONObject? = CompanionStore(context)
            .activityRead(role, "runtime_failure", "latest")?.takeUnless { it.optBoolean("acknowledged") }
        fun recordFailure(context: Context, role: String, stage: String, error: Exception) {
            com.ai.assistance.operit.util.BugNotebook.capture(context, "SubjectLife", stage, error, role = role)
            try {
            AutonomousJournal(context).diagnostic(role, stage, error)
            CompanionStore(context).activityWrite(role, "runtime_failure", "latest", "private") {
                JSONObject().put("id", "latest").put("parent", "private").put("owner", role)
                    .put("at", System.currentTimeMillis()).put("acknowledged", false)
                    .put("summary", "$stage：${error.javaClass.simpleName}；原记录保留，详情见自主运行日志。")
                    .put("error", error.message.orEmpty()).put("stack", com.ai.assistance.operit.util.AppLogger.getStackTraceString(error))
            }
            } catch (save: Exception) {
                com.ai.assistance.operit.util.BugNotebook.capture(context, "SubjectLife", "活动失败详情未保存", save, role = role)
            }
            com.ai.assistance.operit.util.AppLogger.e("SubjectLife", stage, error)
        }
        fun clearFailure(context: Context, role: String, expectedVersion: Int? = null) {
            val store = CompanionStore(context)
            if (store.activityRead(role, "runtime_failure", "latest") != null)
                store.activityWrite(role, "runtime_failure", "latest", "private") {
                    requireNotNull(it)
                    require(expectedVersion == null || it.getInt("version") == expectedVersion) { "已有新的失败记录，请查看后再确认" }
                    it.put("acknowledged", true)
                }
        }
        fun material(kind: String, row: JSONObject, projection: String? = null): JSONObject {
            // Keep the same excerpt and completeness flag without serializing a large receipt twice.
            val text = projection ?: row.toString()
            return JSONObject().put("id", "material:$kind:${row.getString("id")}:${row.optInt("version", 1)}")
                .put("type", kind).put("owner", row.getString("owner")).put("author", row.optString("source", row.getString("owner"))).put("at", row.getLong("at"))
                .put("text", text.take(1200)).put("excerpt", projection != null || text.length > 1200)
                .put("status", "retrieved").put("not_new_occurrence", true).put("subject_private_material", true)
                .put("locator", JSONObject().put("kind", kind).put("id", row.getString("id")).put("version", row.getInt("version")))
        }
        private val running = ConcurrentHashMap<String, String>()
        fun started(role: String, description: String) { running[role] = description }
        fun stopped(role: String) { running.remove(role) }
        fun busy(role: String): String? = running[role]
        val instructions = """
            [活动交接]
            收到用户消息时，可以暂停并正常回复，或自己写短回复后继续原活动，或改变/结束方向。程序不替你说忙。
            用companion_life activity，id为活动ID，details:{choice:"checkpoint|continue|pause|end",note:本次决定}。可附motivation原动机、progress已做步骤、obstacle障碍、next_step接下来想做什么（各≤600字）和expected_version。执行中用checkpoint存进度，不新增安排。continue在本轮结束腾出执行位置后续接同一活动，也可以暂停、改变或结束。
            life_activity给出上次中断原因last_interruption和进度自述。自述不能证明成功。先用companion_life activities和id核对原意与operation_refs，用companion_internal_state get section=action按操作ID查真实回执，或按活动ID查activity_part。成功只代表该步已执行；不重做，不凭中断推断失败。未知或部分结果先核实，失败再试须沿用权限并声明retry_of。
            companion_life events/activities分页查看暂存事件/暂停活动；ack用details.ids标记实际处理的事件，不禁止以后重新认识。未读取不算已处理。安排学习仍沿用companion_explore；经验整理可安排一次明确的organize活动，不需闲置轮询。
        """.trimIndent()
    }
}
