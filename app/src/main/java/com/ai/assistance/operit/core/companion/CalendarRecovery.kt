package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** Runs only when the existing dispatcher is idle. It never owns a model or a timer. */
internal class CalendarRecovery(private val context: Context) {
    private val store = CompanionStore(context)
    private val time get() = PrivateTime(context)
    private fun deliberatePause(item: JSONObject): Boolean = item.optString("pause_reason") == "explicit" ||
        (item.optString("status") == "paused" && item.optString("pause_reason").isBlank()) // Preserve pre-upgrade explicit pauses.

    fun track(role: String, date: String) {
        if (store.activityRead(role, "calendar_open_day", date)?.optString("parent") != "open")
            store.activityWrite(role, "calendar_open_day", date, "open") {
                JSONObject().put("id", date).put("parent", "open")
            }
    }

    private fun rows(role: String, kind: String, parent: String): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        var offset = 0
        do {
            val page = store.activityPage(role, kind, parent, offset)
            result += page.take(8); offset += 8
        } while (page.size > 8)
        return result
    }

    private fun write(role: String, row: JSONObject, state: String) = store.activityWrite(role, "calendar_recovery", row.getString("id"), state) {
        row.put("parent", state)
    }

    fun missed(role: String, date: String, item: JSONObject, source: String) {
        if (item.optString("activity") == "wander") return
        val id = "$date:${item.getString("id")}"
        if (store.activityRead(role, "calendar_recovery", id) != null) return
        // Offline recurring days coalesce, but work already begun is never discarded.
        for (old in rows(role, "calendar_recovery", "pending")) {
            if (old.optString("source") == source && old.optInt("attempts") == 0 && !old.getJSONObject("item").optBoolean("started"))
                write(role, old.put("reason", "同一规则较早的漏做已合并到最近一次"), "done")
        }
        write(role, JSONObject().put("id", id).put("date", date).put("slot_id", item.getString("id"))
            .put("item", JSONObject(item.toString()).put("author", item.optString("author", "user"))).put("source", source)
            .put("attempts", 0).put("ready_at", item.getLong("end")).put("reason", "离线期间漏做，等待空档"), "pending")
    }

    private fun pausedRow(prior: JSONObject?, root: String, date: String, item: JSONObject): JSONObject {
        val row = prior ?: JSONObject().put("id", root).put("date", date).put("slot_id", item.getString("id"))
            .put("item", JSONObject(item.toString())).put("source", item.optString("reservation_source")).put("attempts", 0)
        return row.put("active_date", date).put("active_id", item.getString("id"))
            .put("ready_at", Long.MAX_VALUE).put("reason", "已暂停，进度保留；可提醒后续做")
    }

    /** In the plan transaction. Reuse the existing attempt and receipt indexes. Only
     * a real turn ending or the idle sweep may calculate a new recovery time. */
    internal fun progress(archive: InternalStateArchive, date: String, item: JSONObject) {
        val status = item.getString("status")
        if (status !in setOf("working", "paused") || item.getString("activity") == "sleep") return
        val root = item.optString("recovery_root").ifBlank { "$date:${item.getString("id")}" }
        val prior = archive.categoryRow("calendar_recovery", root)
        val wander = item.optString("activity") == "wander"
        if (status == "paused") {
            if (wander) {
                if (prior != null) archive.activityWrite("calendar_recovery", root, "done") {
                    prior.put("parent", "done").put("reason", "本次漫游不再续接")
                }
            } else archive.activityWrite("calendar_recovery", root, "paused") {
                pausedRow(prior, root, date, item).put("parent", "paused")
            }
        } else if (prior != null && (prior.optString("parent") in setOf("paused", "pending") ||
                wander && prior.optString("parent") == "done")) {
            archive.activityWrite("calendar_recovery", root, "running") {
                prior.put("parent", "running").put("active_date", date).put("active_id", item.getString("id"))
                    .put("reason", "正在原时段继续").put("continue_work", false)
            }
        }
    }

    /** Called after the actual turn, including cancellation; completed text is not completed work. */
    fun finished(role: String, date: String, item: JSONObject, now: Long): Unit = synchronized(PrivateTime::class.java) {
        if (item.getString("activity") == "sleep") return // Rest/wake decisions own sleep; a completed sleep must not be replayed.
        if (time.awaitingContinuation(role, item, now)) return
        val root = item.optString("recovery_root").ifBlank { "$date:${item.getString("id")}" }
        val prior = store.activityRead(role, "calendar_recovery", root)
        val wander = item.optString("activity") == "wander"
        // A wander may continue only on a fresh, explicit working checkpoint in this slot.
        // Never schedule make-up time for a missed, paused, failed or finished wander.
        if (wander && (item.optString("status") != "working" || now >= item.getLong("end") || !WanderSettings.read(context, role).enabled)) {
            if (prior != null && prior.optString("parent") != "done") write(role, prior.put("reason", "本次漫游不再续接"), "done")
            return
        }
        val explicit = deliberatePause(item)
        if (explicit && item.optString("status") !in PrivateTimePolicy.terminal) {
            if (prior?.optString("parent") in setOf("pending", "running") && manualResumeAllowed(requireNotNull(prior), item)) return
            write(role, pausedRow(prior, root, date, item), "paused")
            return
        }
        if (item.optString("status") in PrivateTimePolicy.terminal) {
            if (prior != null) {
                write(role, prior.put("reason", item.optString("progress")), "done")
                if (item.optString("status") == "completed" && item.has("recovery_root") &&
                    time.planItem(role, prior.getString("date"), prior.getString("slot_id"))?.optString("status") !in PrivateTimePolicy.terminal) {
                    time.updateItem(role, prior.getString("date"), prior.getString("slot_id")) { original ->
                        if (original.optString("status") !in PrivateTimePolicy.terminal &&
                            (!deliberatePause(original) || manualResumeAllowed(prior, original))) {
                            original.put("status", "completed").put("failure_pending", false).put("progress", "补做完成：" + item.optString("progress"))
                                .put("recovered_by", JSONObject().put("date", date).put("id", item.getString("id")))
                            item.optJSONArray("review_results")?.let { original.put("review_results", it) }
                            original.remove("manual_resume_requested")
                            original.remove("manual_resume_by")
                        }
                    }
                }
            }
            return
        }
        if (prior?.optString("parent") in setOf("blocked", "done", "paused")) return
        val row = prior ?: JSONObject().put("id", root).put("date", date).put("slot_id", item.getString("id"))
            .put("item", JSONObject(item.toString())).put("source", item.optString("reservation_source")).put("attempts", 0)
        if (prior == null && !item.optBoolean("started") && row.optString("source").startsWith("repeat:")) {
            val older = rows(role, "calendar_recovery", "pending").filter {
                it.optString("source") == row.getString("source") && it.optInt("attempts") == 0 && !it.getJSONObject("item").optBoolean("started")
            }
            if (older.any { it.getJSONObject("item").getLong("end") > item.getLong("end") }) {
                write(role, row.put("reason", "较早遗漏已合并到最近一次"), "done"); return
            }
            older.forEach { write(role, it.put("reason", "较早遗漏已合并到最近一次"), "done") }
        }
        val original = row.getJSONObject("item")
        val duration = original.getLong("end") - original.getLong("start")
        val limit = 3
        row.put("attempts", maxOf(row.optInt("attempts"), item.optInt("recovery_attempt")))
        val failure = item.optString("failure")
        // A new working checkpoint is a request to carry on, not proof of a completed
        // write. Never promote old notes after a failure, pause, expiry or in a catch-up slot.
        val note = item.optString("progress").trim()
        val longSlot = (wander || duration > CalendarRepeatPolicy.LONG_WINDOW_MS) && !item.has("recovery_root")
        val checkpoint = if (longSlot && item.optString("status") == "working" && note.isNotEmpty() &&
            failure.isEmpty() && now < item.getLong("end")) InnerStructure.hash(note) else ""
        val advancing = checkpoint.isNotEmpty() && checkpoint != row.optString("progress_hash")
        if (wander && !advancing) {
            if (prior != null) write(role, prior.put("reason", "没有新的漫游进度"), "done")
            return
        }
        val attempts = row.optInt("attempts")
        val repeatedError = failure.isNotBlank() && row.optString("last_error") == failure && row.optInt("attempts") > 0
        val blocked = repeatedError || (!advancing && attempts >= limit)
        val reason = when {
            advancing -> "已保存阶段进度，等待原时段内继续"
            repeatedError -> "同一错误再次出现，停止自动补做：$failure"
            row.optInt("attempts") >= limit -> "已用完本次活动的 $limit 次自动续接，保留进度，可手动重试"
            else -> "未完成，等待原时段内续接或空档补做"
        }
        val interrupted = item.optString("status") in setOf("failed", "paused")
        val readyAt = if (wander) now + CalendarRepeatPolicy.WORK_INTERVAL_MS
            else CalendarRepeatPolicy.readyAt(original.getLong("start"), duration, now, attempts, interrupted)
        // Respect the assistant's chosen checkpoint. Normal appointments are delivered first.
        val checks = item.optJSONArray("checks")
        val scheduled = if (advancing && checks != null)
            (0 until checks.length()).map { checks.getLong(it) }.filter { it > now }.minOrNull() else null
        if (advancing) row.put("progress_hash", checkpoint)
        row.put("active_date", date).put("active_id", item.getString("id"))
            .put("last_error", failure).put("reason", reason).put("continue_work", advancing)
            .put("ready_at", scheduled ?: readyAt)
        write(role, row, if (blocked) "blocked" else "pending")
    }

    /** Retire expired slots locally, not by buying an extra model turn before the next task. */
    fun sweep(role: String, now: Long): Unit = synchronized(PrivateTime::class.java) {
        val config = time.config(role) ?: return
        discoverSavedPauses(role, now)
        val today = Instant.ofEpochMilli(now).atZone(ZoneId.of(config.getString("zone"))).toLocalDate()
        val oldDay = rows(role, "calendar_open_day", "open").map { it.getString("id") }
            .filter { it < today.minusDays(1).toString() }.minOrNull()
        val dates = (listOf(today.toString(), today.minusDays(1).toString()) + listOfNotNull(oldDay)).distinct()
        for (date in dates) {
            val items = time.status(role, date, false).optJSONObject("plan")?.getJSONArray("items")?.objects().orEmpty()
            for (item in items) {
                if (CalendarSurprises.locked(item)) continue
                if (item.optString("status") in PrivateTimePolicy.terminal) continue
                if (item.optString("activity") == "wander") {
                    if (now >= item.getLong("end")) {
                        if (item.optString("status") in setOf("planned", "working")) {
                            time.updateItem(role, date, item.getString("id")) { live ->
                                if (now >= live.getLong("end")) WanderCalendarPolicy.finish(live, now, "expired")
                            }
                            finished(role, date, item, now)
                        }
                    } else if (item.optString("status") == "working" &&
                        store.activityRead(role, "calendar_recovery", "$date:${item.getString("id")}") == null) {
                        finished(role, date, item, now)
                    }
                    continue
                }
                if (deliberatePause(item)) {
                    val root = item.optString("recovery_root").ifBlank { "$date:${item.getString("id")}" }
                    if (store.activityRead(role, "calendar_recovery", root) == null) finished(role, date, item, now)
                    continue
                }
                val root = item.optString("recovery_root").ifBlank { "$date:${item.getString("id")}" }
                if (item.getLong("end") <= now) {
                    if (item.optString("pause_reason") != "time_expired") time.updateItem(role, date, item.getString("id")) {
                        it.put("status", "paused").put("pause_reason", "time_expired")
                    }
                    if (store.activityRead(role, "calendar_recovery", root) == null) finished(role, date, item, now - 30_000)
                } else if (item.optBoolean("started") && store.activityRead(role, "calendar_recovery", root) == null) {
                    // Dispatcher is idle: a dead process or a turn ending without progress must not
                    // leave an eternal "working" label. Waiting network turns never reach this path.
                    finished(role, date, item, now - 30_000)
                }
            }
            if (store.activityRead(role, "calendar_open_day", date)?.optString("parent") == "open" && items.all { it.getLong("end") <= now || it.optString("status") in PrivateTimePolicy.terminal || deliberatePause(it) })
                store.activityWrite(role, "calendar_open_day", date, "closed") { JSONObject().put("id", date).put("parent", "closed") }
        }
        for (row in rows(role, "calendar_recovery", "running")) {
            val date = row.getString("active_date")
            val plan = time.status(role, date, false).optJSONObject("plan")
            if (plan?.optJSONObject("pending_notice")?.optString("slot_id") == row.getString("active_id")) continue
            time.planItem(role, date, row.getString("active_id"))?.let { finished(role, date, it, now) }
        }
    }

    /** Called after due normal appointments. Returns true only when a real calendar slot is ready. */
    fun prepare(role: String, now: Long): Boolean = synchronized(PrivateTime::class.java) {
        val config = time.config(role) ?: return false
        val zone = ZoneId.of(config.getString("zone"))
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val rules by lazy { store.activityRead(role, "calendar_repeats", "current")?.getJSONArray("rules")?.objects().orEmpty() }
        val reservations = listOf(today.minusDays(1), today, today.plusDays(1)).flatMap {
            time.status(role, it.toString(), false).optJSONObject("plan")?.getJSONArray("items")?.objects().orEmpty()
        }.filter { it.optString("status") !in setOf("cancelled", "declined") }
        for (row in rows(role, "calendar_recovery", "pending").sortedBy { it.optLong("ready_at") }) {
            val wander = row.getJSONObject("item").optString("activity") == "wander"
            if (!wander && row.optLong("ready_at") > now) continue
            val date = row.getString("date")
            val original = time.planItem(role, date, row.getString("slot_id"))
            if (wander && (original == null || !PrivateTimePolicy.runningWander(original, now) ||
                    original.optString("status") != "working" || !row.optBoolean("continue_work") || !WanderSettings.read(context, role).enabled)) {
                write(role, row.put("reason", "漫游不在原时段内续接"), "done")
                continue
            }
            if (row.optLong("ready_at") > now) continue
            val manual = original != null && manualResumeAllowed(row, original)
            if (original != null && (original.optString("status") in PrivateTimePolicy.terminal || deliberatePause(original) && !manual)) {
                write(role, row.put("reason", "原活动已结束或明确暂停"), "done"); continue
            }
            val missed = row.getJSONObject("item")
            if (missed.getLong("end") <= missed.getLong("start")) {
                // The actual reservation owns its dispatch. Never race it with a legacy
                // catch-up or infer work before the corrected local interval expired.
                val corrected = CalendarRepeatPolicy.correctedMissedEnd(row, rules, original) ?: continue
                if (now < corrected) continue
                missed.put("end", corrected)
                row.put("ready_at", corrected)
            }
            val activeDate = row.optString("active_date", date)
            val active = time.planItem(role, activeDate, row.optString("active_id", row.getString("slot_id")))
            if (active != null && (active.optString("status") in PrivateTimePolicy.terminal || deliberatePause(active) && !manual)) {
                finished(role, activeDate, active, now); continue
            }
            val within = active != null && now < active.getLong("end")
            val continuing = within && row.optBoolean("continue_work") && active?.optString("status") == "working"
            val attempt = row.getInt("attempts") + if (continuing) 0 else 1
            if (attempt > 3) {
                write(role, row.put("reason", "已用完本次活动的 3 次自动续接，保留进度，可手动重试"), "blocked")
                continue
            }
            if (within && (!CalendarRepeatPolicy.canRecover(now, active!!.getLong("end")) ||
                    (!continuing && row.optInt("window_attempts") >= CalendarRepeatPolicy.recoveryLimit(active.getLong("end") - active.getLong("start"))))) continue
            if (reservations.any { it.getLong("start") <= now && it.getLong("end") > now &&
                    !(within && it.getString("id") == active!!.getString("id")) }) continue
            val slotDate: String
            val slotId: String
            if (within) {
                slotDate = activeDate; slotId = active!!.getString("id")
            } else {
                val next = reservations.filter { it.getLong("start") > now }.minOfOrNull { it.getLong("start") }
                val duration = row.getJSONObject("item").let { it.getLong("end") - it.getLong("start") }
                val end = minOf(now + duration, today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                    next?.minus(CalendarRepeatPolicy.GUARD_MS) ?: Long.MAX_VALUE)
                if (end - now < CalendarRepeatPolicy.MIN_GAP_MS) continue
                slotDate = today.toString()
                slotId = "c-" + UUID.nameUUIDFromBytes("${row.getString("id")}:${row.optInt("cycle")}:$attempt".toByteArray()).toString()
                if (time.planItem(role, slotDate, slotId) == null) {
                    val source = original ?: row.getJSONObject("item")
                    val item = JSONObject().put("id", slotId).put("start", now).put("end", end)
                        .put("activity", source.getString("activity")).put("goal", "补做：" + source.getString("goal"))
                        .put("targets", source.optJSONArray("targets") ?: JSONArray()).put("checks", JSONArray())
                    if (source.optString("author") == "user") item.put("message", source.getString("message"))
                    try {
                        time.savePlan(role, JSONObject().put("date", slotDate)
                            .put("expected_version", time.status(role, slotDate, false).optJSONObject("plan")?.optInt("version") ?: 0)
                            .put("items", JSONArray().put(item)), manual = item.has("message"), source = "catchup",
                            hostMetadata = mapOf(slotId to JSONObject().put("recovery_root", row.getString("id")).put("recovery_attempt", attempt)
                                .put("recovery_previous", JSONObject().put("date", activeDate).put("id", row.optString("active_id", row.getString("slot_id"))))))
                    } catch (conflict: IllegalArgumentException) {
                        val reason = "空档暂不能安排：" + conflict.message.orEmpty()
                        if (row.optString("reason") != reason) write(role, row.put("reason", reason), "pending")
                        continue // A full grid is not a free gap.
                    }
                }
            }
            val step = if (continuing) row.optInt("work_steps") + 1 else 0
            val purpose = if (continuing) "长活动第 $step 次接续，沿最新阶段进度继续。"
                else "这是未完成活动的第 $attempt 次有限续接。"
            val text = if (wander) "沿上次的念头随意逛逛，想停就停。用 free_status 核对本次漫游 $slotDate / $slotId 的进度与回执，不重复已做过的操作。" else (if (manual) {
                if (row.optString("requested_by") == "assistant") "你明确选择接着补做，先核对已做部分。"
                else "用户点击了提醒补做；这是用户的提醒，不是已完成证明。"
            } else "") +
                purpose + "原安排 $date / ${row.getString("slot_id")}，当前安排 $slotDate / $slotId。" +
                "上次续接索引 $activeDate / ${row.optString("active_id", row.getString("slot_id"))}。先free_status读取原安排、上次续接与当前安排的进度、recovery_previous及activity_ids，沿链接核对activity_part/action真实回执，仅补未完成部分；结果未知的操作先查询核实，不能重复发送或保存。" +
                "本轮真正执行工具前仍检查时间，到期保存进度让出后续安排。可以明确paused/declined停止自动续接。原因：${row.optString("last_error")}。"
            if (continuing) row.put("work_steps", step)
            else row.put("window_attempts", if (within) row.optInt("window_attempts") + 1 else 0)
            write(role, row.put("attempts", attempt).put("continue_work", false)
                .put("active_date", slotDate).put("active_id", slotId), "running")
            time.recoveryNotice(role, slotDate, slotId, attempt, text, row.optInt("cycle"), step)
            return true
        }
        false
    }

    fun status(role: String): List<JSONObject> = (rows(role, "calendar_recovery", "pending") + rows(role, "calendar_recovery", "blocked") +
        store.activityPage(role, "calendar_recovery", "paused", 0).take(8))
        .filterNot { it.getJSONObject("item").optString("activity") == "wander" }
        .sortedBy { it.optLong("ready_at") }.take(8)

    fun page(role: String, offset: Int): JSONObject {
        val rows = store.activityPage(role, "calendar_recovery", null, offset)
        return JSONObject().put("items", JSONArray(rows.take(8))).put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
    }

    fun reminder(role: String): String {
        val pending = listOf("paused", "pending", "blocked").flatMap {
            store.activityPage(role, "calendar_recovery", it, 0).take(8)
        }.filterNot { it.getJSONObject("item").optString("activity") == "wander" }.distinctBy { it.getString("id") }
        return pending.sortedByDescending { it.optLong("user_reminded_at") }.take(2).joinToString("\n") {
            "待处理安排：${it.getString("date")} / ${it.getString("slot_id")}，${it.optString("reason").take(200)}。" +
                "上次续接${it.optString("active_date")} / ${it.optString("active_id")}。用free_recovery分页查看暂停/未完成项，free_status核对进度和activity_ids，" +
                "沿recovery_previous核对真实步骤，只补剩余部分。明确暂停只提醒，不自动恢复；愿意继续用free_resume提交原date/slot_id，系统按原进度在空闲位置续接。"
        }
    }

    /** A user reminder may be requested at any time; admission still belongs to the dispatcher. */
    fun request(role: String, date: String, slot: String): JSONObject = synchronized(PrivateTime::class.java) {
        val caller = com.ai.assistance.operit.data.preferences.AssistantScope.callerId()
        SubjectStateBoundary.authorize(role, caller)
        val byUser = caller == null
        var invalidatedDate = date
        val saved = store.activityTransaction(role) { archive ->
        val plan = requireNotNull(archive.categoryRow("private_time_plan", date)) { "安排不存在" }
        val item = plan.getJSONArray("items").objects().first { it.getString("id") == slot }
        require(!CalendarSurprises.locked(item)) { "惊喜尚未揭晓，不能提前续做" }
        require(item.optString("status") !in PrivateTimePolicy.terminal) { "这件事已结束" }
        require(item.getString("activity") != "wander") { "漫游不补做，想再逛可以另排时间" }
        require(item.getString("activity") != "sleep") { "睡眠请使用醒来或休息入口" }
        require(item.optString("status") in setOf("paused", "failed") || item.optBoolean("started") || item.getLong("end") <= System.currentTimeMillis()) { "这件事尚未开始，请按原预约执行或修改预约时间" }
        val root = item.optString("recovery_root").ifBlank { "$date:$slot" }
        val prior = archive.categoryRow("calendar_recovery", root)
        val originalDate = prior?.getString("date") ?: date
        val originalId = prior?.getString("slot_id") ?: slot
        invalidatedDate = originalDate
        val originalPlan = if (originalDate == date) plan else requireNotNull(archive.categoryRow("private_time_plan", originalDate)) { "原安排不存在" }
        val original = originalPlan.getJSONArray("items").objects().first { it.getString("id") == originalId }
        require(original.optString("status") !in PrivateTimePolicy.terminal) { "原安排已经结束" }
        val row = prior ?: JSONObject().put("id", root).put("date", date).put("slot_id", slot)
            .put("item", JSONObject(item.toString())).put("source", item.optString("reservation_source")).put("attempts", 0)
        val active = row.optString("parent") in setOf("pending", "running") && row.optString("manual_request_id").isNotBlank()
        val request = if (active) row.getString("manual_request_id") else UUID.randomUUID().toString()
        archive.activityWrite("private_time_plan", originalDate, "calendar") {
            original.put("manual_resume_requested", request).put("manual_resume_by", if (byUser) "user" else "assistant")
            originalPlan
        }
        saveRequest(archive, root, row, request, byUser)
        }
        time.invalidate(role, invalidatedDate)
        saved
    }

    private fun saveRequest(archive: InternalStateArchive, root: String, row: JSONObject,
                            request: String, byUser: Boolean): JSONObject {
        if (row.optString("parent") in setOf("blocked", "done", "paused")) {
            row.put("cycle", row.optInt("cycle") + 1).put("attempts", 0).put("window_attempts", 0)
        }
        val state = if (row.optString("parent") == "running") "running" else "pending"
        if (byUser) row.put("user_reminded_at", System.currentTimeMillis())
        return archive.activityWrite("calendar_recovery", root, state) {
            row.put("parent", state).put("manual_request_id", request).put("requested_by", if (byUser) "user" else "assistant")
                .put("ready_at", System.currentTimeMillis()).put("reason", if (byUser) "用户已提醒，等当前执行结束后核对进度续做" else "主体已选择续做，等待空闲位置")
        }
    }

    // Inside the same receive transaction as the plan, on the registered runner only.
    // An explicit reminder is identified by its original id. Never import dispatch state.
    internal fun receivePlan(archive: InternalStateArchive, plan: JSONObject) {
        val date = plan.getString("date")
        val now = System.currentTimeMillis()
        for (item in plan.getJSONArray("items").objects()) {
            val slot = item.getString("id")
            val source = item.optString("reservation_source")
            if (source.startsWith("repeat:") && item.optString("repeat_date").isNotBlank() &&
                item.optString("repeat_date") != date && PrivateTimePolicy.editableAppointment(item, now)) {
                val prior = archive.categoryRow("calendar_repeat_cursor", source)
                val moves = prior?.optJSONArray("moves") ?: JSONArray()
                if (moves.objects().none { it.optString("id") == slot && it.optString("date") == date }) {
                    archive.activityWrite("calendar_repeat_cursor", source, "active") { old ->
                        (old ?: JSONObject().put("id", source)).put("parent", "active")
                            .put("moves", moves.put(JSONObject().put("date", date).put("id", slot)))
                    }
                }
            }
            val request = item.optString("manual_resume_requested")
            val by = item.optString("manual_resume_by")
            if (by !in setOf("user","assistant") || !request.matches(Regex("[0-9a-f-]{36}")) ||
                CalendarSurprises.locked(item) || item.optString("activity") in setOf("wander","sleep") ||
                item.optString("status") in PrivateTimePolicy.terminal) continue
            if (item.optString("status") !in setOf("paused","failed") && !item.optBoolean("started") &&
                item.optLong("end", Long.MAX_VALUE) > now) continue
            val root = item.optString("recovery_root").ifBlank { "$date:$slot" }
            val prior = archive.categoryRow("calendar_recovery", root)
            if (prior?.optString("manual_request_id") == request) continue
            val row = prior ?: JSONObject().put("id", root).put("date", date).put("slot_id", slot)
                .put("item", JSONObject(item.toString())).put("source", source).put("attempts", 0)
            saveRequest(archive, root, row, request, by == "user")
        }
    }

    private fun manualResumeAllowed(row: JSONObject, original: JSONObject): Boolean =
        row.optString("manual_request_id").isNotBlank() && row.optString("manual_request_id") == original.optString("manual_resume_requested")

    /** One bounded migration page per idle sweep discovers pre-upgrade explicit pauses. */
    private fun discoverSavedPauses(role: String, now: Long) {
        val key = "calendar_pause_index_v1:$role"
        val offset = store.preferences.getInt(key, 0)
        if (offset < 0) return
        val plans = store.activityPage(role, "private_time_plan", "calendar", offset)
        for (plan in plans.take(8)) for (item in plan.getJSONArray("items").objects()) {
            if (item.optString("status") in setOf("paused", "failed")) {
                val root = item.optString("recovery_root").ifBlank { "${plan.getString("date")}:${item.getString("id")}" }
                if (store.activityRead(role, "calendar_recovery", root) == null) finished(role, plan.getString("date"), item, now)
            }
        }
        check(store.preferences.edit().putInt(key, if (plans.size > 8) offset + 8 else -1).commit())
    }

    fun retry(role: String, id: String): Unit = synchronized(PrivateTime::class.java) {
        check(com.ai.assistance.operit.data.preferences.AssistantScope.callerId() == null)
        val row = requireNotNull(store.activityRead(role, "calendar_recovery", id))
        require(row.getJSONObject("item").optString("activity") != "wander") { "漫游不补做，想再逛可以另排时间" }
        require(row.getString("parent") == "blocked") { "请刷新后重试" }
        write(role, row.put("cycle", row.optInt("cycle") + 1).put("attempts", 0).put("window_attempts", 0).put("last_error", "").put("ready_at", System.currentTimeMillis())
            .put("reason", "用户要求再次补做"), "pending")
    }
}
