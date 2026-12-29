package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects

/** Uses the existing assistant archive and dispatcher. Nothing here calls a model or writes
 * psychological state. Reads of the calendar never load past plans or memory contents. */
internal class PrivateTime(private val context: Context) {
    private val store = CompanionStore(context)
    private val cachePrefix = context.filesDir.absolutePath + ":"
    fun config(role: String): JSONObject? {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        return cached("$role:config") { store.activityRead(role, "private_time_config", "current") }
    }
    private fun plan(role: String, date: String) = cached("$role:$date") { store.activityRead(role, "private_time_plan", date) }
    private fun cached(key: String, read: () -> JSONObject?): JSONObject? {
        val now = android.os.SystemClock.elapsedRealtime()
        if (cache.size > 64) cache.entries.removeAll { now - it.value.first >= 30_000 }
        while (cache.size >= 128) cache.entries.minByOrNull { it.value.first }?.let { cache.remove(it.key, it.value) } ?: break
        val entry = cache[cachePrefix + key]
        val text = if (entry != null && now - entry.first < 30_000) entry.second else read()?.toString().also {
            if (it == null || it.length <= 64_000) cache[cachePrefix + key] = now to it
            while (cache.values.sumOf { value -> value.second?.length?.toLong() ?: 0L } > 512_000L)
                cache.entries.minByOrNull { entry -> entry.value.first }?.let { entry -> cache.remove(entry.key, entry.value) } ?: break
        }
        return text?.let(::JSONObject)
    }
    internal fun invalidate(role: String, date: String = "config") {
        cache.remove(cachePrefix + "$role:$date")
        cache.remove(cachePrefix + "$role:recent-plans")
    }

    fun configure(role: String, a: JSONObject, manual: Boolean = false): JSONObject {
        SubjectContracts.fields(a, setOf("expected_version", "enabled", "start", "end", "zone", "sleep_time", "fatigue_episode", "fatigue_threshold") +
            if (manual) setOf("memory_location") else emptySet())
        PrivateTimePolicy.validateConfig(a)
        val row = store.activityWrite(role, "private_time_config", "current", "settings") { old ->
            require(a.getInt("expected_version") == (old?.getInt("version") ?: 0)) { "配置版本已变化，请先读取" }
            JSONObject(a.toString()).apply {
                remove("expected_version")
                for (key in listOf("sleep_time", "fatigue_episode", "fatigue_threshold"))
                    if (!has(key) && old?.has(key) == true) put(key, old.get(key))
                PrivateTimePolicy.validateConfig(this)
            }
                .put("id", "current").put("parent", "settings").put("owner", role)
                .put("memory_location", if (manual) a.optString("memory_location") else old?.optString("memory_location").orEmpty())
                .put("at", System.currentTimeMillis())
        }
        invalidate(role)
        synchronized(PrivateTime::class.java) {
            val roles = store.preferences.getStringSet("calendar_roles", emptySet()).orEmpty().toSet() + role
            check(store.preferences.edit().putStringSet("calendar_roles", roles).commit())
        }
        try { com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context) }
        catch (failure: Exception) { com.ai.assistance.operit.util.BugNotebook.capture(context, "Calendar", "安排已保存，后台服务刷新失败", failure, role = role) }
        return row
    }

    fun status(role: String, date: String? = null, menu: Boolean = true) = statusFor(role, date, menu, null)

    fun userStatus(role: String, date: String): JSONObject {
        check(AssistantScope.callerId() == null) { "用户日历只供本人查看" }
        return statusFor(role, date, false, "user")
    }

    fun assistantStatus(role: String, date: String? = null) = statusFor(role, date, true, "assistant")

    private fun visiblePlan(role: String, date: String, viewer: String?, now: Long): JSONObject? {
        val snapshot = plan(role, date) ?: return null
        val shown = CalendarSurprises.visiblePlan(store, role, snapshot, viewer, now)
        if (shown.getInt("version") != snapshot.getInt("version")) invalidate(role, date)
        return shown
    }

    private fun statusFor(role: String, date: String?, menu: Boolean, viewer: String?): JSONObject {
        val c = config(role)
        val selected = date?.also(LocalDate::parse) ?: c?.let { PrivateTimePolicy.upcoming(it, System.currentTimeMillis()).date }
        return JSONObject().put("configuration", c ?: JSONObject.NULL)
            .put("setup_required", c == null).put("date", selected ?: JSONObject.NULL)
            .put("plan", selected?.let { visiblePlan(role, it, viewer, System.currentTimeMillis()) } ?: JSONObject.NULL)
            .put("grid_minutes", PrivateTimePolicy.GRID_MINUTES).put("grid_count", 96).put("grid_capacity", PrivateTimePolicy.GRID_CAPACITY)
            .put("now", System.currentTimeMillis()).apply {
                if ((menu || viewer != null) && c != null && selected != null) {
                    PrivateTimePolicy.irregularDay(ZoneId.of(c.getString("zone")), LocalDate.parse(selected))
                        ?.let { put("local_day", it) }
                }
                if (menu) {
                    val options = WanderSettings.read(context, role)
                    put("wander", JSONObject().put("enabled", options.enabled).put("self_schedule", options.selfSchedule)
                        .put("minutes", options.minutes).put("allow_extend", options.allowExtend))
                    put("menu", PrivateTimePolicy.menu).put("operations", PrivateTimePolicy.help + "\n" + CalendarAppointmentChanges.instructions + "\n" + CalendarEventEdits.instructions)
                }
            }
    }
    fun history(role: String, offset: Int): JSONObject {
        val rows = store.activityPage(role, "private_time_plan", "calendar", offset)
        return JSONObject().put("items", JSONArray(rows.take(8).map {
            JSONObject().put("date", it.getString("date")).put("version", it.getInt("version"))
                .put("items", JSONArray(it.getJSONArray("items").objects().map { item ->
                    JSONObject().put("id", item.getString("id")).put("activity", item.getString("activity")).put("status", item.getString("status")).apply {
                        if (item.optBoolean("surprise")) for (field in listOf("start", "end", "author", "surprise", "locked"))
                            put(field, item.get(field))
                    }
                }))
        })).put("next_offset", if (rows.size > 8) offset + 8 else JSONObject.NULL)
    }
    fun savePlan(role: String, a: JSONObject, manual: Boolean = false, source: String = "calendar", hostMetadata: Map<String, JSONObject> = emptyMap()): JSONObject = synchronized(PrivateTime::class.java) {
        val request = JSONObject(a.toString())
        require(!request.has("surprise")) { "surprise 请放在 items 里的单次安排上" }
        val date = a.getString("date")
        val day = LocalDate.parse(date)
        val quick = request.has("wander")
        val id = if (quick) "w-" + java.util.UUID.randomUUID() else null
        val row = store.activityTransaction(role) { archive ->
            val c = requireNotNull(archive.categoryRow("private_time_config", "current")) { "先free_config定义自己的自由时间" }
                .put("start", "00:00").put("end", "00:00")
            val now = System.currentTimeMillis()
            val neighbors = archive.neighbors(day)
            val old = archive.categoryRow("private_time_plan", date)
            val existing = old?.getJSONArray("items")?.objects().orEmpty()
            val rules = archive.categoryRow("calendar_repeats", "current")?.getJSONArray("rules")?.objects().orEmpty()
            val projected = WanderCalendarPolicy.project(day, rules, existing)
            val options by lazy { WanderSettings.read(context, role) }
            if (quick) {
                SubjectContracts.fields(request, setOf("date", "expected_version", "wander", "minutes"))
                val mode = SubjectContracts.choice(request, "wander", setOf("now", "random"))
                val minutes = if (request.has("minutes")) SubjectContracts.integer(request, "minutes") else options.minutes
                val taken = existing + neighbors + projected
                val start = WanderCalendarPolicy.choose(PrivateTimePolicy.window(c, day), now, minutes, mode == "now", taken)
                val item = JSONObject().put("id", id).put("start", start).put("end", start + minutes * 60_000L)
                    .put("activity", "wander").put("goal", WanderCalendarPolicy.TITLE)
                if (manual) item.put("message", WanderCalendarPolicy.TITLE)
                request.put("items", JSONArray().put(item))
            }
            val input = request.getJSONArray("items")
            val secrets = mutableMapOf<String, String>()
            for (index in 0 until input.length()) {
                val item = input.getJSONObject(index)
                if (!item.has("surprise")) continue
                require(source == "calendar" && !quick && hostMetadata.isEmpty()) { "惊喜仅支持单次普通安排" }
                require(manual == (AssistantScope.callerId() == null)) { "惊喜只能由本人设置" }
                require(c.getBoolean("enabled")) { "请先启用时间表" }
                val booking = CalendarSurprises.booking(item, manual, now)
                secrets[booking.getString("id")] = SubjectContracts.text(item, "goal", SubjectContracts.JSON_CHARS)
                input.put(index, booking)
            }
            val items = input.objects()
            for (item in items) {
                require(!item.has("reservation_source")) { "预约来源由宿主保存" }
                val selfWander = !manual && source == "calendar" && item.optString("activity") == "wander"
                item.put("reservation_source", if (quick || selfWander) "wander" else source)
                if (!source.startsWith("repeat:")) {
                    require(projected.none { it.getString("id") == item.getString("id") }) { "此 id 已由重复安排占用，请另选" }
                }
                if (manual) {
                    require(item.optString("message").isNotBlank()) { "请留言说明为什么在这个时间叫醒他" }
                    item.put("author", "user")
                } else {
                    require(!item.has("author") && !item.has("message")) { "安排者与用户留言由宿主记录，不可冒写" }
                    item.put("author", "assistant")
                }
                val previous = existing.firstOrNull { it.getString("id") == item.getString("id") }
                require(previous?.optBoolean("surprise") != true) { "惊喜不能用 free_plan 覆盖，请用 free_edit 或 free_edit_content" }
                if (previous != null && previous.optString("reservation_source").startsWith("repeat:")) {
                    require(previous.getLong("start") == item.getLong("start") && previous.getLong("end") == item.getLong("end")) {
                        "重复安排改时间请用free_edit，并明确scope=occurrence或following"
                    }
                }
                if (item.getString("activity") == "wander") {
                    require(c.getBoolean("enabled")) { "请先启用时间表" }
                    val repeated = source.startsWith("repeat:")
                    WanderCalendar.requireScheduling(options, !manual && !repeated && previous == null)
                    require(repeated || item.getLong("start") >= now) { "请选择未来时间，立即漫游请用 wander=now" }
                    WanderCalendar.checkLength(options, item.getLong("end") - item.getLong("start"),
                        previous?.let { it.getLong("end") - it.getLong("start") }, !manual)
                }
            }
            val updated = PrivateTimePolicy.plan(c, request, old, now).put("calendar_mode", "daily").put("owner", role)
            val saved = updated.getJSONArray("items").objects()
            // Two rules can first intersect far in the future. An unexpanded wander must
            // yield to the ordinary occurrence, not leave both waiting on one another.
            val outstanding = if (source.startsWith("repeat:")) projected.filterNot { occurrence ->
                items.any { it.getString("id") == occurrence.getString("id") } ||
                    occurrence.optString("activity") == "wander" && items.none { it.optString("activity") == "wander" }
            } else projected
            WanderCalendarPolicy.validate(saved + neighbors, outstanding)
            for (item in saved) hostMetadata[item.getString("id")]?.let { metadata ->
                for (key in metadata.keys()) item.put(key, metadata.get(key))
            }
            for (item in saved) secrets[item.getString("id")]?.let { body ->
                item.put("surprise", true).put("locked", true)
                archive.saveCalendarSecret(item, body)
            }
            archive.activityWrite("private_time_plan", date, "calendar") { updated }
        }
        invalidate(role, date)
        CalendarRecovery(context).track(role, date)
        try { com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context) }
        catch (failure: Exception) { com.ai.assistance.operit.util.BugNotebook.capture(context, "Calendar", "安排已保存，后台服务刷新失败", failure, role = role) }
        if (quick) row.put("wander_slot_id", id)
        row
    }

    private fun InternalStateArchive.neighbors(day: LocalDate): List<JSONObject> =
        listOf(day.minusDays(1), day.plusDays(1)).flatMap {
            categoryRow("private_time_plan", it.toString())?.getJSONArray("items")?.objects().orEmpty()
        }

    private fun InternalStateArchive.validateDay(day: LocalDate, plan: JSONObject, changedId: String, neighbors: List<JSONObject> = neighbors(day)) {
        val rules = categoryRow("calendar_repeats", "current")?.getJSONArray("rules")?.objects().orEmpty()
        val items = plan.getJSONArray("items").objects()
        WanderCalendarPolicy.validate(items + neighbors, WanderCalendarPolicy.project(day, rules, items), items.first { it.getString("id") == changedId })
    }

    private fun InternalStateArchive.reviewRequest(activity: String, frame: String): JSONObject? {
        var offset = 0
        while (true) {
            val parts = categoryPage("activity_part", offset, 9, activity)
            parts.take(8).firstOrNull { it.optString("kind") == "request" &&
                it.optJSONObject("content")?.optString("frame_id") == frame }?.let { return it }
            if (parts.size <= 8) return null
            offset += 8
        }
    }

    fun progress(role: String, a: JSONObject): JSONObject = synchronized(PrivateTime::class.java) {
        require(!a.has("surprise")) { "请用 free_plan 新建惊喜，不能把进度设为惊喜" }
        val date = a.getString("date")
        // Only a completed review asserts a change. A partial draft must never block a pause or cancellation.
        val receipts = mutableMapOf<String, JSONObject?>()
        val memories = mutableMapOf<String, JSONObject>()
        val memory by lazy { com.ai.assistance.operit.core.memory.DailyMemoryStore(context) }
        if (a.optString("status") == "completed") {
            val slot = plan(role, date)?.getJSONArray("items")?.objects()?.firstOrNull { it.getString("id") == a.getString("slot_id") }
            if (slot?.optString("activity") == "review") {
                val changes = (a.optJSONArray("review_results") ?: slot.optJSONArray("review_results"))?.objects()
                    .orEmpty().filter { it.optString("organization") == "changed" }
                // Materialize the report journal and read the other database before taking the calendar transaction.
                if (changes.any { (it.optJSONArray("record_refs")?.length() ?: 0) > 0 }) store.readPrivateCategories(role)
                for (change in changes) {
                    val ids = change.optJSONArray("action_ids") ?: continue
                    for (i in 0 until ids.length()) {
                        val id = ids.getString(i)
                        val action = store.actionRead(role, id)?.takeIf { it.optString("parent") == "private" && it.optString("owner") == role }
                        receipts[id] = action
                        if (change.optString("target") == "memory" && action != null) ReviewEvidence.memoryId(action)?.let { uuid ->
                            memory.record(role, uuid)?.let { memories[uuid] = it }
                        }
                    }
                }
            }
        }
        val memoryScope = if (memories.isEmpty()) role else memory.identityScope(role)
        val row = store.activityTransaction(role) { archive ->
            val proof = ReviewEvidence(role, archive::categoryRow, { activity, frame -> archive.reviewRequest(activity, frame) }, memories, memoryScope)
            saveProgress(archive, role, a, proof, receipts)
        }
        progressSaved(role, date)
        val item = row.getJSONArray("items").objects().first { it.getString("id") == a.getString("slot_id") }
        if (item.optString("status") in PrivateTimePolicy.terminal)
            CalendarRecovery(context).finished(role, date, item, System.currentTimeMillis())
        // Completion can propagate to an original slot on the same day.
        return requireNotNull(plan(role, date))
    }

    internal fun saveProgress(archive: InternalStateArchive, role: String, a: JSONObject,
                              proof: ReviewEvidence? = null, receipts: Map<String, JSONObject?> = emptyMap(),
                              activity: String? = null): JSONObject {
        val date = a.getString("date")
        val current = requireNotNull(archive.categoryRow("private_time_plan", date)) { "当天没有计划" }
        val slot = current.getJSONArray("items").objects().firstOrNull { it.getString("id") == a.getString("slot_id") }
        if (activity != null) {
            requireNotNull(slot) { "原安排已变化，请重新读取" }
            val latest = PrivateTimePolicy.latestActivity(slot)
            require(latest == null || latest == activity) { "本时段已有更新的活动，请先用 free_status 核对最新进度和回执" }
            if (a.getString("status") == "working") require(System.currentTimeMillis() in slot.getLong("start") until slot.getLong("end")) {
                "原时段已结束或尚未开始，先free_plan重新安排，不自动顺延"
            }
        }
        if (slot?.optString("activity") == "wander") {
            val now = System.currentTimeMillis()
            require(now < slot.getLong("end")) { "漫游已到期，请另排时间" }
            if (a.optString("status") == "working")
                require(WanderSettings.read(context, role).enabled && (slot.optBoolean("started") || now >= slot.getLong("start"))) {
                    "漫游未开启或尚未到点"
                }
        }
        val input = if (slot != null && CalendarSurprises.locked(slot)) {
            require(AssistantScope.callerId() == role) { "请使用本人的预约取消入口" }
            CalendarSurprises.requireAuthor(slot, "assistant", System.currentTimeMillis())
            require(a.optString("status") == "cancelled") { "揭晓前只能取消自己的惊喜，不能登记进度" }
            CalendarSurprises.cancel(archive, slot)
            // No free-form notes or reviews can survive cancellation of an unopened gift.
            JSONObject().put("slot_id", slot.getString("id")).put("expected_version", a.get("expected_version"))
                .put("status", "cancelled").put("note", "已取消")
        } else a
        val saved = archive.activityWrite("private_time_plan", date, "calendar") {
            PrivateTimePolicy.progress(current, input, proof) { id -> receipts[id] }
                .put("updated_at", System.currentTimeMillis())
        }
        val item = requireNotNull(slot)
        CalendarRecovery(context).progress(archive, date, item)
        val status = item.getString("status")
        if (activity == null && (status == "paused" || status in PrivateTimePolicy.terminal)) {
            // A later calendar pause withdraws an unclaimed continuation.
            PrivateTimePolicy.latestActivity(item)?.let { id ->
                val ready = archive.categoryRow("life_activity", id)
                if (ready?.optString("phase") == "ready" && ready.optString("owner") == role)
                    archive.activityWrite("life_activity", id, "pending") {
                        if (status == "paused")
                            ActivityCheckpoint.decide(ready, "pause", item.getString("progress"), JSONObject(), System.currentTimeMillis())
                        else ready.put("phase", "paused").put("parent", "pending")
                            .put("last_interruption", "calendar_$status").put("interrupted_at", System.currentTimeMillis())
                    }
            }
        }
        val failureId = "$date:${a.getString("slot_id")}"
        if (archive.categoryRow("calendar_failure", failureId) != null)
            archive.activityWrite("calendar_failure", failureId, "acknowledged") { old ->
                requireNotNull(old).put("parent", "acknowledged")
            }
        return saved
    }

    internal fun progressSaved(role: String, date: String) {
        invalidate(role, date)
        try { com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context) }
        catch (failure: Exception) { com.ai.assistance.operit.util.BugNotebook.capture(context, "Calendar", "安排已保存，后台服务刷新失败", failure, role = role) }
    }

    /** User-facing edits reuse the plan reducer and the same archive transaction/version check. */
    fun moveAppointment(role: String, date: String, id: String, expected: Int, start: Long, end: Long): JSONObject = synchronized(PrivateTime::class.java) {
        val result = store.activityTransaction(role) { archive ->
            val c = requireNotNull(archive.categoryRow("private_time_config", "current")) { "请先设置时间表" }
                .put("start", "00:00").put("end", "00:00")
            val destination = Instant.ofEpochMilli(start).atZone(ZoneId.of(c.getString("zone"))).toLocalDate().toString()
            val now = System.currentTimeMillis()
            val old = requireNotNull(archive.categoryRow("private_time_plan", date)) { "当天没有安排" }
            require(old.getInt("version") == expected) { "安排已变化，请重新读取" }
            val item = old.getJSONArray("items").objects().firstOrNull { it.getString("id") == id } ?: error("安排不存在")
            val assistant = AssistantScope.callerId() != null
            if (item.optBoolean("surprise")) CalendarSurprises.requireAuthor(item, if (assistant) "assistant" else "user", now)
            require(assistant || PrivateTimePolicy.userMayEdit(item)) { "助手安排的内容请划线留言，由助手决定如何修改" }
            if (item.getString("activity") == "wander") {
                val options = WanderSettings.read(context, role)
                WanderCalendar.requireScheduling(options, false)
                WanderCalendar.checkLength(options, end - start, item.getLong("end") - item.getLong("start"), assistant)
                if (PrivateTimePolicy.runningWander(item, now)) {
                    val day = LocalDate.parse(date)
                    require(start == item.getLong("start") && destination == date && end > now && end <= PrivateTimePolicy.window(c, day).end) {
                        "进行中的漫游只能调整今天的结束时间，停止请取消"
                    }
                    item.put("end", end).put("checks", JSONArray(item.getJSONArray("checks").let { checks ->
                        (0 until checks.length()).map { checks.getLong(it) }.filter { it < end }
                    }))
                    archive.validateDay(day, old, id)
                    return@activityTransaction archive.activityWrite("private_time_plan", date, "calendar") { old.put("updated_at", now) }
                }
            }
            require(PrivateTimePolicy.editableAppointment(item, now) && start > now) { "安排已启动，不能修改预约" }
            val moved = JSONObject(item.toString())
            if (destination != date) moved.put("id", "m-${java.util.UUID.randomUUID()}")
            val shift = start - item.getLong("start")
            moved.put("start", start).put("end", end).put("checks", JSONArray(item.getJSONArray("checks").let { checks ->
                (0 until checks.length()).map { checks.getLong(it) + shift }.filter { it > start && it < end }
            }))
            val target = if (destination == date) old else archive.categoryRow("private_time_plan", destination)
            // Validate the new date and capacity before committing either side of the move.
            val input = JSONObject().apply {
                for (key in listOf("id", "start", "end", "activity", "goal", "targets", "checks", "author", "message", "reservation_source"))
                    if (moved.has(key)) put(key, moved.get(key))
            }
            val changed = PrivateTimePolicy.plan(c, JSONObject().put("date", destination)
                .put("expected_version", target?.getInt("version") ?: 0).put("items", JSONArray().put(input)), target, now)
                .put("id", destination).put("parent", "calendar").put("owner", role).put("calendar_mode", "daily")
            val destinationItem = changed.getJSONArray("items").objects().first { it.getString("id") == moved.getString("id") }
            for (key in listOf("annotation_thread", "user_comment_count", "original_goal", "original_message", "last_edited_by", "last_edited_at"))
                if (item.has(key)) destinationItem.put(key, item.get(key))
            if (item.optString("reservation_source").startsWith("repeat:"))
                changed.getJSONArray("items").objects().first { it.getString("id") == moved.getString("id") }
                    .put("repeat_date", item.optString("repeat_date", date))
            if (CalendarSurprises.locked(item)) {
                destinationItem.put("surprise", true).put("locked", true)
                CalendarSurprises.reschedule(archive, item, destinationItem)
            }
            val day = LocalDate.parse(destination)
            val neighbors = listOf(day.minusDays(1), day.plusDays(1)).flatMap { neighbor ->
                archive.categoryRow("private_time_plan", neighbor.toString())?.getJSONArray("items")?.objects().orEmpty()
                    .filterNot { neighbor.toString() == date && it.getString("id") == id }
            }
            archive.validateDay(day, changed, moved.getString("id"), neighbors)
            if (destination != date) archive.activityWrite("private_time_plan", date, "calendar") {
                old.apply { item.put("status", "cancelled").put("progress", "已改期至$destination").put("moved_to", destination) }
            }
            val saved = archive.activityWrite("private_time_plan", destination, "calendar") { changed }
            val source = item.optString("reservation_source")
            if (source.startsWith("repeat:") && destination != date) {
                archive.activityWrite("calendar_repeat_cursor", source, "active") { oldCursor ->
                    val cursor = oldCursor ?: JSONObject().put("id", source).put("parent", "active")
                    val moves = cursor.optJSONArray("moves")?.objects().orEmpty().filterNot { it.getString("id") == id }
                    cursor.put("moves", JSONArray(moves + JSONObject().put("date", destination).put("id", moved.getString("id"))))
                }
            }
            saved
        }
        val destination = result.getString("date")
        invalidate(role, date); invalidate(role, destination)
        CalendarRecovery(context).track(role, date)
        CalendarRecovery(context).track(role, destination)
        result
    }

    fun editAppointment(role: String, date: String, id: String, expectedVersion: Int, start: Long, end: Long): JSONObject =
        changeAppointment(role, date, id, expectedVersion) { c, current, now ->
            PrivateTimePolicy.editAppointment(c, current, id, expectedVersion, start, end, now)
        }

    fun deleteAppointment(role: String, date: String, id: String, expectedVersion: Int): JSONObject =
        changeAppointment(role, date, id, expectedVersion, stopping = true) { _, current, now ->
            val item = current.getJSONArray("items").objects().first { it.getString("id") == id }
            val note = if (PrivateTimePolicy.runningWander(item, now)) "用户停止了本次漫游" else "用户删除了这条尚未开始的安排，不再按此预约唤醒"
            PrivateTimePolicy.progress(current, JSONObject().put("date", date).put("slot_id", id)
                .put("expected_version", expectedVersion).put("status", "cancelled")
                .put("note", listOf(item.optString("progress"), note).filter { it.isNotBlank() }.joinToString("\n"))) { null }
                .put("updated_at", now)
        }

    private fun changeAppointment(role: String, date: String, id: String, expectedVersion: Int, stopping: Boolean = false,
        change: (JSONObject, JSONObject, Long) -> JSONObject): JSONObject = synchronized(PrivateTime::class.java) {
        check(AssistantScope.callerId() == null) { "此入口仅供用户修改预约" }
        val day = LocalDate.parse(date)
        val row = store.activityTransaction(role) { archive ->
            val c = requireNotNull(archive.categoryRow("private_time_config", "current")) { "自由时间配置不存在，请刷新" }
            val current = requireNotNull(archive.categoryRow("private_time_plan", date)) { "当天安排已不存在，请刷新" }
            require(current.getInt("version") == expectedVersion) { "安排已发生变化，请重新打开便签后再修改" }
            val item = current.getJSONArray("items").objects().firstOrNull { it.getString("id") == id }
                ?: error("这条安排已不存在，请刷新")
            require(PrivateTimePolicy.userMayEdit(item)) { "助手安排的内容请划线留言，由助手决定如何修改" }
            val now = System.currentTimeMillis()
            require(PrivateTimePolicy.editableAppointment(item, now) || stopping && PrivateTimePolicy.runningWander(item, now)) {
                "这条安排已启动或结束，不能再当作未开始的预约修改"
            }
            if (item.optBoolean("surprise")) CalendarSurprises.requireAuthor(item, "user", now)
            val changed = change(c.put("start", "00:00").put("end", "00:00"), current, now)
            if (CalendarSurprises.locked(item)) {
                if (stopping) CalendarSurprises.cancel(archive, item)
                else CalendarSurprises.reschedule(archive, item, changed.getJSONArray("items").objects().first { it.getString("id") == id })
            }
            if (!stopping) archive.validateDay(day, changed, id)
            archive.activityWrite("private_time_plan", date, "calendar") { changed }
        }
        invalidate(role, date)
        if (stopping) {
            val stopped = row.getJSONArray("items").objects().first { it.getString("id") == id }
            if (stopped.getString("activity") == "wander") CalendarRecovery(context).finished(role, date, stopped, System.currentTimeMillis())
        }
        try { com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context) }
        catch (failure: Exception) { com.ai.assistance.operit.util.BugNotebook.capture(context, "Calendar", "预约修改已保存，后台服务刷新失败", failure, role = role) }
        row
    }

    fun anyEnabled() = store.preferences.getStringSet("calendar_roles", emptySet()).orEmpty().any { unified(it) }

    fun unified(role: String) = config(role)?.optBoolean("enabled") == true

    fun reserve(role: String, at: Long, purpose: String, activity: String, id: String = java.util.UUID.randomUUID().toString(),
                source: String = "calendar", userMessage: String? = null): JSONObject {
        val c = requireNotNull(config(role)) { "请先启用时间表" }
        val date = Instant.ofEpochMilli(at).atZone(ZoneId.of(c.getString("zone"))).toLocalDate()
        val existing = plan(role, date.toString())
        val nextReserved = if (source == "idle") existing?.getJSONArray("items")?.objects().orEmpty()
            .filter { it.optString("status") !in PrivateTimePolicy.terminal + setOf("paused", "failed") && it.getLong("start") > at }
            .minOfOrNull { it.getLong("start") } else null
        val end = minOf(at + 15 * 60_000L, date.plusDays(1).atStartOfDay(ZoneId.of(c.getString("zone"))).toInstant().toEpochMilli(), nextReserved ?: Long.MAX_VALUE)
        if (existing?.getJSONArray("items")?.objects()?.any { it.getString("id") == id } == true)
            return CalendarActivityReceipt.reservation(role, existing, id, source)
        val item = JSONObject().put("id", id).put("start", at).put("end", end)
            .put("activity", activity).put("goal", purpose).put("checks", JSONArray()).put("targets", JSONArray())
        if (userMessage != null) item.put("message", userMessage)
        val saved = savePlan(role, JSONObject().put("date", date.toString()).put("expected_version", existing?.optInt("version") ?: 0)
            .put("items", JSONArray().put(item)), manual = userMessage != null, source = source)
        return CalendarActivityReceipt.reservation(role, saved, id, source)
    }

    fun cancelReservations(role: String, source: String): JSONObject {
        // The user's one-minute invitation and the assistant's reminders both use
        // "contact". Declining an invitation is a separate, explicit slot decision.
        fun cancellable(item: JSONObject) = item.optString("reservation_source") == source &&
            item.optString("author") == "assistant" && item.optString("status") !in PrivateTimePolicy.terminal
        var offset = 0
        var count = 0
        val revisions = JSONArray()
        while (true) {
            val page = store.activityPage(role, "private_time_plan", "calendar", offset)
            if (page.isEmpty()) break
            for (p in page.take(8)) {
                val date = p.getString("date")
                if (p.getJSONArray("items").objects().none(::cancellable)) continue
                val before = count
                val saved = store.activityWrite(role, "private_time_plan", date, "calendar") { current ->
                    requireNotNull(current).getJSONArray("items").objects().filter(::cancellable).forEach {
                        it.put("status", "cancelled").put("progress", "明确暂停此来源的后续安排")
                        count++
                    }
                    current
                }
                if (count > before) revisions.put(JSONArray().put(date).put(saved.getInt("version")))
                invalidate(role, date)
            }
            if (page.size <= 8) break
            offset += 8
        }
        // Two distinct operations in one activity can both cancel one appointment.
        return JSONObject().put("calendar", true).put("cancelled", count).put("source", source)
            .apply { if (count > 0) put("generation", InnerStructure.hash(revisions)) }
    }

    /** A bounded read of today's reservations; no psychological state is manufactured. */
    fun occupied(role: String, now: Long = System.currentTimeMillis()): Boolean = currentItems(role, now).isNotEmpty()

    /** A standalone delivery can use at most ten minutes. Leave the normal
     * calendar guard intact. An already scheduled chat can still carry mail. */
    internal fun canFitNotice(role: String, now: Long): Boolean {
        val c = config(role)?.takeIf { it.optBoolean("enabled") } ?: return true
        val date = Instant.ofEpochMilli(now).atZone(ZoneId.of(c.getString("zone"))).toLocalDate()
        val until = now + 600_000L + CalendarRepeatPolicy.GUARD_MS
        val wanderEnabled by lazy { WanderSettings.read(context, role).enabled }
        return listOf(date.minusDays(1), date, date.plusDays(1)).none { day ->
            plan(role, day.toString())?.optJSONArray("items")?.objects().orEmpty().any { item ->
                item.getLong("start") < until && item.getLong("end") > now &&
                    item.optString("status") !in PrivateTimePolicy.terminal + setOf("paused", "failed") &&
                    (item.optString("activity") != "wander" || wanderEnabled)
            }
        }
    }

    fun currentItems(role: String, now: Long): List<JSONObject> {
        val c = config(role) ?: return emptyList()
        if (!c.optBoolean("enabled")) return emptyList()
        val date = Instant.ofEpochMilli(now).atZone(ZoneId.of(c.getString("zone"))).toLocalDate()
        val wanderEnabled by lazy { WanderSettings.read(context, role).enabled }
        return listOf(date.minusDays(1), date).flatMap { plan(role, it.toString())?.getJSONArray("items")?.objects().orEmpty() }
            .filter { now >= it.getLong("start") && now < it.getLong("end") &&
                (it.optString("activity") != "wander" || wanderEnabled) &&
                it.optString("status") !in PrivateTimePolicy.terminal + setOf("paused", "failed") }
    }

    internal fun activityTrigger(role: String, activity: String): String? =
        store.activityRead(role, "activity", activity)?.optString("trigger")?.removePrefix("wake:")

    fun slot(role: String, trigger: String): Pair<String, JSONObject>? {
        val actual = if (trigger.startsWith("resume:")) {
            val id = trigger.removePrefix("resume:").substringBeforeLast(":")
            activityTrigger(role, id) ?: return null
        } else trigger
        return locate(role, actual)?.let { (plan, item) -> plan.getString("date") to item }
    }

    private fun locate(role: String, actual: String): Pair<JSONObject, JSONObject>? {
        if (!actual.startsWith("free:")) return null
        val date = actual.removePrefix("free:").substringBefore(":")
        val id = PrivateTimePolicy.triggerSlot(actual.removePrefix("free:$date:")) ?: return null
        val snapshot = plan(role, date) ?: return null
        val item = snapshot.getJSONArray("items").objects().firstOrNull { it.getString("id") == id } ?: return null
        return snapshot to item
    }

    internal fun activityProgress(role: String, activity: String, choice: String, note: String): JSONObject? {
        if (choice != "pause" && choice != "continue") return null
        val trigger = activityTrigger(role, activity)?.takeIf { it.startsWith("free:") } ?: return null
        val linked = locate(role, trigger)
        if (linked == null && choice == "pause") return null
        val (plan, item) = requireNotNull(linked) { "原安排已变化，请用 free_status 核对后再决定" }
        if (choice == "pause") {
            val latest = PrivateTimePolicy.latestActivity(item)
            if (item.optString("status") in PrivateTimePolicy.terminal || latest != null && latest != activity ||
                item.optString("activity") == "wander" && System.currentTimeMillis() >= item.getLong("end")) return null
        }
        return JSONObject().put("date", plan.getString("date")).put("slot_id", item.getString("id"))
            .put("expected_version", plan.getInt("version")).put("status", if (choice == "pause") "paused" else "working").put("note", note)
    }

    internal fun awaitingContinuation(role: String, item: JSONObject, now: Long): Boolean {
        if (item.optString("status") != "working" || now >= item.getLong("end")) return false
        val id = PrivateTimePolicy.latestActivity(item) ?: return false
        return store.activityRead(role, "life_activity", id)?.optString("phase") == "ready"
    }

    fun finishAttempt(role: String, trigger: String, outcome: String, error: String = "", now: Long = System.currentTimeMillis()): Unit = synchronized(PrivateTime::class.java) {
        val (date, selected) = slot(role, trigger) ?: return
        val latest = PrivateTimePolicy.latestActivity(selected)
        if (latest != null) {
            val delivered = if (trigger.startsWith("resume:")) trigger.removePrefix("resume:").substringBeforeLast(":")
                else ActivityNotes.scheduledId(role, "wake:$trigger")
            if (latest != delivered) return
        }
        val continuing = awaitingContinuation(role, selected, now)
        if (continuing && outcome != "failed") return
        // Each automatic idle ticket represents one opportunity. A named runtime_wait and an
        // ordinary appointment can still have unfinished work after a quiet reply.
        val slotId = selected.getString("id")
        val quietIdle = if (outcome == "completed" && selected.optString("reservation_source") == "idle" &&
            slotId.startsWith("idle:") && trigger == "free:$date:$slotId:start") {
            val activityId = ActivityNotes.scheduledId(role, "wake:$trigger")
            val activity = store.activityRead(role, "activity", activityId)
            val life = store.activityRead(role, "life_activity", activityId)
            activity?.optString("status") == "quiet" && activity.optString("trigger") == "wake:$trigger" &&
                (life == null || life.optString("phase") == "completed" && !life.has("progress_note"))
        } else false
        val saved = store.activityWrite(role, "private_time_plan", date, "calendar") { current ->
            requireNotNull(current)
            val item = current.getJSONArray("items").objects().first { it.getString("id") == slotId }
            if (continuing) {
                // A failed operation is still a real receipt. Keep its warning, but
                // do not replace an explicit continuation with a separate retry.
                item.put("failure", error.take(1200)).put("failure_at", now).put("failure_pending", true)
            } else if (item.optString("activity") == "wander") {
                WanderCalendarPolicy.finish(item, now, outcome, error)
            } else if (quietIdle && item.optString("reservation_source") == "idle" && item.optString("activity") == "other" &&
                item.optString("author") == "assistant" && item.optString("status") == "planned" &&
                !item.has("progress") && !item.has("manual_resume_requested") && !item.has("recovery_attempt")) {
                item.put("status", "completed").put("progress", "本次空闲判断已安静结束")
            } else if (item.optString("status") !in PrivateTimePolicy.terminal && item.optString("pause_reason") != "explicit" &&
                (outcome != "completed" || now >= item.getLong("end"))) {
                item.put("status", if (outcome == "failed") "failed" else "paused")
                    .put("pause_reason", if (now >= item.getLong("end")) "time_expired" else outcome)
                if (outcome == "failed") item.put("failure", error.take(1200)).put("failure_at", System.currentTimeMillis()).put("failure_pending", true)
            }
            current
        }
        invalidate(role, date)
        val failed = saved.getJSONArray("items").objects().first { it.getString("id") == selected.getString("id") }
        CalendarRecovery(context).finished(role, date, failed, now)
        if (failed.optBoolean("failure_pending")) {
            val id = "$date:${failed.getString("id")}"
            store.activityWrite(role, "calendar_failure", id, "pending") {
                JSONObject().put("id", id).put("parent", "pending").put("date", date).put("slot_id", failed.getString("id"))
            }
        }
    }

    fun failureReminder(role: String): String {
        val failed = store.activityPage(role, "calendar_failure", "pending", 0).take(2).mapNotNull { ref ->
            val date = ref.getString("date")
            plan(role, date)?.getJSONArray("items")?.objects()?.firstOrNull {
                it.getString("id") == ref.getString("slot_id") && it.optBoolean("failure_pending")
            }?.let { date to it }
        }
        val errors = failed.joinToString("\n") { (date, item) ->
            "未完成活动：$date / ${item.getString("id")} ${item.getString("goal").take(160)}；进度：${item.optString("progress").take(240)}；错误：${item.optString("failure").take(500)}。先处理当下活动，之后自行决定重试、改期、放弃或暂不处理；用free_status核对回执，不能重放未知操作。"
        }
        return listOf(errors, CalendarRecovery(context).reminder(role), CalendarComments(context).reminder(role)).filter { it.isNotBlank() }.joinToString("\n")
    }

    internal fun planItem(role: String, date: String, id: String): JSONObject? =
        plan(role, date)?.getJSONArray("items")?.objects()?.firstOrNull { it.getString("id") == id }

    internal fun updateItem(role: String, date: String, id: String, update: (JSONObject) -> Unit) {
        if (planItem(role, date, id) == null) return
        store.activityWrite(role, "private_time_plan", date, "calendar") { current ->
            requireNotNull(current)
            current.getJSONArray("items").objects().firstOrNull { it.getString("id") == id }?.let(update)
            for (key in listOf("pending_notice", "pending_invitation")) {
                val pending = current.optJSONObject(key) ?: continue
                val item = current.getJSONArray("items").objects().firstOrNull { it.getString("id") == pending.optString("slot_id") }
                if (item != null && item.optString("status") in PrivateTimePolicy.terminal + setOf("paused", "failed")) current.remove(key)
            }
            current
        }
        invalidate(role, date)
    }

    internal fun recoveryNotice(role: String, date: String, id: String, attempt: Int, text: String, cycle: Int = 0, step: Int = 0) {
        store.activityWrite(role, "private_time_plan", date, "calendar") { current ->
            requireNotNull(current)
            val item = current.getJSONArray("items").objects().first { it.getString("id") == id }
            // Productive rounds must have distinct durable delivery IDs without spending a retry.
            val key = if (step > 0) "$date:$id:work:$cycle:$step" else "$date:$id:recover:$cycle:$attempt"
            item.put("status", "planned").put("started", true).put("pause_reason", "").put("recovery_attempt", attempt)
            item.remove("failure"); item.put("failure_pending", false)
            val activities = item.optJSONArray("activity_ids") ?: JSONArray()
            activities.put(ActivityNotes.scheduledId(role, "wake:free:$key"))
            item.put("activity_ids", activities)
            current.put("pending_notice", JSONObject().put("key", key).put("slot_id", id).put("text", text))
        }
        invalidate(role, date)
    }

    fun sleepChoice(role: String, a: JSONObject): JSONObject {
        require(a.getString("choice") in setOf("sleep", "decline", "defer")) { "choice: sleep|decline|defer" }
        SubjectContracts.text(a, "note")
        if (a.getString("choice") == "defer") require(a.getLong("until") > System.currentTimeMillis()) { "延期时间须在未来" }
        val row = store.activityWrite(role, "private_time_sleep", "current", "settings") { old ->
            JSONObject(a.toString()).put("id", "current").put("parent", "settings").put("owner", role)
                .put("at", System.currentTimeMillis()).put("fatigue_latched", old?.optBoolean("fatigue_latched") ?: false)
        }
        invalidate(role, "sleep")
        return row
    }

    fun dailyPlan(role: String, now: Long, claim: (String, String) -> SubjectLife.Work?): SubjectLife.Work? {
        val c = config(role) ?: return null
        if (!c.getBoolean("enabled") || !com.ai.assistance.operit.data.sync.CloudChatSync.get(context).runsSharedWork(role)) return null
        val today = Instant.ofEpochMilli(now).atZone(ZoneId.of(c.getString("zone"))).toLocalDate()
        // Midnight opens a single opportunity. The caller gates chat, calls and sleep.
        val planKey = "daily-plan:$today"
        if (store.activityRead(role, "life_run", planKey) == null) {
            // Without a date, free_status can select a different day's activity window.
            return claim(planKey, "今天是$today（${c.getString("zone")}）。要不要给今天安排点什么？" +
                "先用 companion_life action=free_status details={\"date\":\"$today\"} 核对今天的安排和空档。" +
                "保留已有安排，想加时再用 free_plan 增补，也可以不加。是否给园园留言由你决定。")
        }
        return null
    }

    fun next(role: String, chat: String, now: Long, invitationsOnly: Boolean = false, automatic: Boolean = true, claim: (String, String) -> SubjectLife.Work?): SubjectLife.Work? {
        val c = config(role) ?: return null
        if (!c.getBoolean("enabled")) return null
        if (automatic && !com.ai.assistance.operit.data.sync.CloudChatSync.get(context).runsSharedWork(role)) return null
        if (automatic) {
            CalendarRepeats(context).prepare(role, now)
            CalendarRecovery(context).sweep(role, now)
        }
        val wanderEnabled = WanderSettings.read(context, role).enabled
        val pendingKey = if (invitationsOnly) "pending_invitation" else "pending_notice"
        // Include the just-ended window so the last slot gets one wrap-up opportunity.
        val zone = ZoneId.of(c.getString("zone"))
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        for (date in listOf(today.minusDays(1).toString(), today.toString()).distinct()) {
            val p = visiblePlan(role, date, null, now) ?: continue
            if (now > p.getLong("window_end") + 3_600_000) continue // no stale replay storm
            var pending = p.optJSONObject(pendingKey)
            if (pending == null) {
                if (PrivateTimePolicy.due(JSONObject(p.toString()), now, invitationsOnly, wanderEnabled) == null) continue
                val saved = store.activityWrite(role, "private_time_plan", date, "calendar") { current ->
                    requireNotNull(current)
                    // Recompute from the locked current version; never overwrite a new choice
                    // with the dispatcher snapshot. The notice is a durable outbox.
                    if (!current.has(pendingKey)) PrivateTimePolicy.due(current, now, invitationsOnly, wanderEnabled)?.let { notice ->
                        val slot = current.getJSONArray("items").objects().first { it.getString("id") == notice.slotId }
                        val priorActivities = slot.optJSONArray("activity_ids") ?: JSONArray()
                        val text = if (slot.getString("activity") == "wander" && priorActivities.length() == 0) notice.text
                            else notice.text + " 本时段之前的活动索引：$priorActivities。先companion_life activities按id核对原进度，再读activity_part/action真实回执；索引不代表已经执行。"
                        current.put(pendingKey, JSONObject().put("key", notice.key).put("text", text).put("slot_id", notice.slotId))
                        priorActivities.put(ActivityNotes.scheduledId(role, "wake:free:${notice.key}"))
                        slot.put("activity_ids", priorActivities)
                    }
                    current
                }
                invalidate(role, date)
                pending = saved.optJSONObject(pendingKey) ?: continue
            }
            val pendingItem = planItem(role, date, pending.getString("slot_id"))
            if (pendingItem == null || CalendarSurprises.locked(pendingItem) || pendingItem.getLong("end") <= now ||
                pendingItem.optString("activity") == "wander" && !wanderEnabled ||
                pendingItem.optString("status") in PrivateTimePolicy.terminal + setOf("paused", "failed")) {
                store.activityWrite(role, "private_time_plan", date, "calendar") { current -> requireNotNull(current).apply { remove(pendingKey) } }
                invalidate(role, date)
                continue
            }
            val key = pending.getString("key")
            val work = claim("free:$key", (if (invitationsOnly) "你正在休息，这是用户提前安排的叫醒留言。可以拒绝或继续休息；愿意醒来按原rest报告更新，不把送达当作同意。\n" else "") + pending.getString("text"))
            store.activityWrite(role, "private_time_plan", date, "calendar") { current ->
                requireNotNull(current)
                if (current.optJSONObject(pendingKey)?.optString("key") == key) current.remove(pendingKey)
                current
            }
            invalidate(role, date)
            if (work != null) return work
        }
        if (invitationsOnly) return null
        if (automatic && CalendarRecovery(context).prepare(role, now))
            return next(role, chat, now, automatic = false, claim = claim)
        val choice = cached("$role:sleep") { store.activityRead(role, "private_time_sleep", "current") }
        if (choice?.optString("choice") == "defer" && choice.getLong("until") <= now)
            claim("sleep-defer:${choice.getInt("version")}", "你自己延后的睡觉时间到了。现在要睡、拒绝还是再延后？sleep_choice保存选择；睡觉再通过正常rest报告采用。")?.let { return it }
        val time = c.optString("sleep_time")
        if (time.isNotBlank()) {
            val at = today.atTime(LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()
            if (now in at until at + 3_600_000 && (choice?.optLong("at") ?: 0) < at) claim("sleep-time:$today:$time",
                "你自定义的睡觉提醒时间到了。现在要睡一会、拒绝还是延后？用sleep_choice保存，不想睡不必睡；睡眠与清醒整理分开安排。")?.let { return it }
        }
        // Only a subject/user-bound real episode is considered fatigue. Rest drive, number of
        // requests and clock time are not silently converted into a new fatigue score.
        val fatigue = c.optString("fatigue_episode")
        if (fatigue.isNotBlank()) {
            val episode = cached("$role:fatigue:$fatigue") { store.activityRead(role, "episode", fatigue) }?.optJSONObject("content")
            val intensity = episode?.optDouble("intensity", Double.NaN) ?: Double.NaN
            val high = intensity.isFinite() && intensity >= c.getDouble("fatigue_threshold")
            val latched = choice?.optBoolean("fatigue_latched") ?: false
            if (high != latched) {
                store.activityWrite(role, "private_time_sleep", "current", "settings") { old ->
                    (old ?: JSONObject().put("id", "current").put("parent", "settings")).put("fatigue_latched", high)
                }
                invalidate(role, "sleep")
                if (high) return claim("sleep-fatigue:${choice?.optInt("version", 0) ?: 0}:$now",
                    "你指定的疲劳事件：${fatigue}强度达到自定提醒线（$intensity）。要不要睡一会？可以拒绝或延后，sleep_choice保存。提醒不改变任何感受，也不自动入睡。")
            }
        }
        return null
    }

    fun essence(role: String, offset: Int = 0): JSONObject {
        val row = store.activityRead(role, "private_time_essence", "current") ?: return JSONObject().put("version", 0).put("draft", "").put("confirmed", "")
        require(offset >= 0)
        return JSONObject(row.toString()).apply {
            for (key in listOf("draft", "confirmed")) {
                val full = row.optString(key)
                put(key, full.drop(offset).take(1200)).put("${key}_next_offset", if (full.length > offset + 1200) offset + 1200 else JSONObject.NULL)
            }
        }
    }
    fun saveEssence(role: String, a: JSONObject, confirm: Boolean): JSONObject {
        val sourceRecords = if (confirm) JSONArray() else a.optJSONArray("source_records") ?: JSONArray()
        sourceRecords.objects().forEach { ref ->
            val kind = ref.getString("kind"); val id = ref.getString("id")
            require(kind in setOf("inner", "episode", "experience", "direction", "union", "dream_understanding")) { "source_records.kind未知" }
            val row = if (kind == "inner") InnerStructure.record(InternalStateStore(context).read(role), id) else store.activityRead(role, kind, id)
            require(row?.optInt("version") == ref.getInt("version")) { "精华来源记录或版本不存在，请先实际读取" }
        }
        val bindings = if (!confirm) (a.optJSONArray("source_actions") ?: JSONArray()).let { ids ->
            require(ids.length() + sourceRecords.length() > 0 || a.getString("text").isBlank()) { "精华草稿须关联实际来源操作source_actions或已有理解source_records" }
            JSONArray((0 until ids.length()).map { index ->
                val id = ids.getString(index)
                val action = requireNotNull(store.actionRead(role, id)) { "来源操作不存在：$id" }
                require(action.optString("status") == "completed" && action.optJSONObject("receipt")?.optBoolean("success") == true) { "来源操作没有成功返回" }
                id
            })
        } else null
        val row = store.activityWrite(role, "private_time_essence", "current", "private") { old ->
            require(a.getInt("expected_version") == (old?.getInt("version") ?: 0)) { "精华版本已变化，请先essence_get" }
            val result = old ?: JSONObject().put("id", "current").put("parent", "private").put("owner", role)
            if (confirm) {
                require(a.getBoolean("confirmed")) { "只有明确确认才进入上下文" }
                require(result.has("draft")) { "先保存草稿" }
                require(SubjectMaterialBudget.estimate(result.getString("draft")) <= 384) { "精华全文超过384 token材料份额；草稿仍在，请再提炼或归档部分内容，未替换当前精华" }
                result.put("confirmed", result.getString("draft")).put("confirmed_sources", JSONObject().put("actions", result.getJSONArray("source_actions")).put("records", result.optJSONArray("source_records") ?: JSONArray()))
                    .put("confirmed_at", System.currentTimeMillis())
            } else result.put("draft", a.getString("text")).put("source_actions", bindings).put("source_records", sourceRecords)
            result.put("at", System.currentTimeMillis())
        }
        return JSONObject().put("saved", true).put("version", row.getInt("version")).put("confirmed", confirm)
    }

    /** A small current-plan index lets ordinary daytime requests reconsider arrangements.
     * Completed progress remains a subject report; actual outcomes must still be read from
     * the existing operation receipts. No numerical emotion-to-calendar rule is introduced. */
    private fun planMaterials(role: String, input: String): List<JSONObject> {
        val now = System.currentTimeMillis()
        val c = config(role) ?: return emptyList()
        val date = PrivateTimePolicy.upcoming(c, now).date
        val current = plan(role, date)
        val recent = cached("$role:recent-plans") {
            JSONObject().put("items", JSONArray(store.activityPage(role, "private_time_plan", "calendar", 0).take(8)))
        }?.getJSONArray("items")?.objects().orEmpty()
        val query = InnerMaterialSelection.terms(input)
        val candidates = (listOfNotNull(current) + recent).distinctBy { it.getString("date") }.flatMap { p ->
            p.getJSONArray("items").objects().map { p to it }
        }.filter { (p, item) -> item.getString("status") !in PrivateTimePolicy.terminal || p.optLong("updated_at") >= now - 86_400_000 }
        val selected = candidates.sortedWith(compareByDescending<Pair<JSONObject, JSONObject>> { (_, item) ->
            InnerMaterialSelection.terms(item.getString("goal") + " " + item.optString("progress")).count { it in query }
        }.thenBy { (_, item) -> if (item.getString("status") in PrivateTimePolicy.terminal) 1 else 0 }
            .thenBy { (_, item) -> kotlin.math.abs(item.getLong("start") - now) }).firstOrNull() ?: return emptyList()
        val (p, item) = selected
        val index = JSONObject().put("date", p.getString("date")).put("slot_id", item.getString("id"))
            .put("activity", item.getString("activity")).put("status", item.getString("status"))
            .put("start", item.getLong("start")).put("end", item.getLong("end"))
            .put("goal", item.getString("goal").take(160)).put("progress", item.optString("progress").take(160))
            .put("scheduling_enabled", c.getBoolean("enabled"))
        return listOf(JSONObject().put("id", "material:private-plan:${p.getString("date")}:${item.getString("id")}:${p.getInt("version")}")
            .put("type", "private_time_plan").put("status", "retrieved").put("owner", role).put("author", role)
            .put("at", p.optLong("updated_at")).put("not_new_occurrence", true).put("subject_private_material", true)
            .put("index_only", true).put("text", index.toString() + "\n这是可重新考虑的安排。结合当前情绪、驱力、需要和新的理解，可保持、修改、暂停或结束；progress是自述，实际结果须核对action/activity_part。")
            .put("locator", JSONObject().put("tool", "companion_life free_status").put("date", p.getString("date"))
                .put("slot_id", item.getString("id")).put("version", p.getInt("version"))))
    }

    fun setupInstruction(role: String): String = if (config(role) == null)
        "\n[自由时间待定义]先用companion_life free_status看菜单，自行定义时段；OB位置由园园在私域页面指定。未设置不自动预约。"
        else ""

    fun materials(role: String, input: String = ""): List<JSONObject> = buildList {
        addAll(planMaterials(role, input))
        val e = store.activityRead(role, "private_time_essence", "current")
        if (!e?.optString("confirmed").isNullOrBlank()) add(JSONObject().put("id", "essence:${e!!.getInt("version")}")
            .put("type", "confirmed_essence").put("status", "retrieved").put("owner", role).put("author", role).put("at", e.getLong("confirmed_at"))
            .put("text", e.getString("confirmed")).put("subject_private_material", true).put("not_new_occurrence", true)
            .put("locator", JSONObject().put("tool", "companion_life essence_get").put("version", e.getInt("version"))))
    }

    companion object {
        private val cache = ConcurrentHashMap<String, Pair<Long, String?>>()
    }
}
