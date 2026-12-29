package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Chosen calendar commitments, not an idle-time or psychological controller. */
internal object PrivateTimePolicy {
    val activities = setOf("explore", "review", "diary", "write", "sleep", "wander", "other")
    val targets = setOf("memory", "diary", "reading", "files", "context", "summary", "todos",
        "personality", "relationships", "directions", "internal_state", "dreams", "essence")
    val terminal = setOf("completed", "cancelled", "declined")
    const val GRID_MINUTES = 15
    const val GRID_CAPACITY = 2
    data class Window(val date: String, val start: Long, val end: Long)
    data class Notice(val key: String, val text: String, val slotId: String)

    /** Editing an appointment must never rewrite an activity that has already been delivered. */
    fun editableAppointment(item: JSONObject, now: Long): Boolean =
        item.optString("status") == "planned" && item.optLong("start") > now && !item.optBoolean("started") &&
            (item.optJSONArray("notice_keys")?.length() ?: 0) == 0 &&
            (item.optJSONArray("activity_ids")?.length() ?: 0) == 0

    fun runningWander(item: JSONObject, now: Long): Boolean =
        item.optString("activity") == "wander" && item.optString("status") in setOf("planned", "working") &&
            now in item.getLong("start") until item.getLong("end")

    fun userMayEdit(item: JSONObject): Boolean = item.optString("author") == "user" || item.optString("activity") == "wander"

    fun editAppointment(c: JSONObject, old: JSONObject, id: String, expectedVersion: Int,
        start: Long, end: Long, now: Long): JSONObject {
        val previous = old.getJSONArray("items").objects().firstOrNull { it.getString("id") == id }
            ?: error("这条安排已不存在，请刷新")
        require(editableAppointment(previous, now)) { "这条安排已启动或结束，不能再当作未开始的预约修改" }
        require(start > now && end > start) { "请选择未来的开始时间，结束时间须晚于开始" }
        val changed = JSONObject().apply {
            for (key in listOf("id", "activity", "goal", "targets", "author", "message", "reservation_source"))
                if (previous.has(key)) put(key, previous.get(key))
            put("start", start).put("end", end)
            val shift = start - previous.getLong("start")
            val checks = previous.getJSONArray("checks")
            put("checks", JSONArray((0 until checks.length()).map { checks.getLong(it) + shift }
                .filter { it > start && it < end }))
        }
        return plan(c, JSONObject().put("date", old.getString("date")).put("expected_version", expectedVersion)
            .put("items", JSONArray().put(changed)), old, now)
    }

    fun window(c: JSONObject, date: LocalDate): Window = window(ZoneId.of(c.getString("zone")), date,
        LocalTime.parse(c.getString("start")), LocalTime.parse(c.getString("end")))

    /** Both endpoints are local choices. Keep the earlier offset in overlaps and java.time's
     * gap shift. Only when that shift inverts the interval do we retain its requested length. */
    fun window(zone: ZoneId, date: LocalDate, start: LocalTime, end: LocalTime): Window {
        if (start == LocalTime.MIDNIGHT && end == start) return Window(date.toString(),
            date.atStartOfDay(zone).toInstant().toEpochMilli(), date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        val from = date.atTime(start)
        val until = (if (end <= start) date.plusDays(1) else date).atTime(end) // equal means a full day
        val resolved = from.atZone(zone)
        val at = resolved.toInstant().toEpochMilli()
        // A missing date (or missing last hour) cannot become tomorrow's second reservation.
        if (resolved.toLocalDate() != date) return Window(date.toString(), at, at)
        var stop = until.atZone(zone).toInstant().toEpochMilli()
        if (stop <= at && resolved.toLocalDateTime() != from) stop = at + Duration.between(from, until).toMillis()
        if (end > start) stop = minOf(stop, date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        return Window(date.toString(), at, stop)
    }

    /** The clock face still has 96 labels. Actual reservations use absolute quarter-hour cells. */
    fun irregularDay(zone: ZoneId, date: LocalDate): JSONObject? {
        val day = window(zone, date, LocalTime.MIDNIGHT, LocalTime.MIDNIGHT)
        if (day.end - day.start == 86_400_000L) return null
        val step = GRID_MINUTES * 60_000L
        val cells = if (day.end <= day.start) 0 else Math.floorDiv(day.end - 1, step) - Math.floorDiv(day.start, step) + 1
        return JSONObject().put("start", day.start).put("end", day.end).put("elapsed_grid_count", cells)
            .put("note", "grid_count 是当地钟面格数。实际时段为 start 至 end（不含）。拨钟跳过重复预约起点时顺延，若结束不再晚于起点则保留原定时长，最迟至当天结束。重叠钟点取第一次。起点落到次日时跳过本次。")
    }

    fun upcoming(c: JSONObject, now: Long): Window {
        val zone = ZoneId.of(c.getString("zone"))
        val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        // Use the previous actual day: a date-line change can remove a whole local date.
        val yesterday = window(c, date.atStartOfDay(zone).minusNanos(1).toLocalDate())
        if (now in yesterday.start until yesterday.end) return yesterday
        val today = window(c, date)
        if (today.start < today.end && now < today.end) return today
        val next = date.plusDays(1).atTime(LocalTime.parse(c.getString("start"))).atZone(zone)
        return window(c, next.toLocalDate())
    }

    fun validateConfig(c: JSONObject) {
        require(c.get("enabled") is Boolean) { "enabled须为布尔值" }
        window(c, LocalDate.of(2026, 1, 1))
        if (c.optString("sleep_time").isNotBlank()) LocalTime.parse(c.getString("sleep_time"))
        if (c.optString("fatigue_episode").isNotBlank()) {
            val threshold = c.getDouble("fatigue_threshold")
            require(threshold.isFinite() && threshold >= 0.0) { "fatigue_threshold须为非负数，与所选事件强度同量纲" }
        }
    }

    private fun checkPlanVersion(request: JSONObject, current: Int) {
        SubjectContracts.expect(!request.isNull("expected_version"), "expected_version", "REQUIRED_VERSION",
            "先用free_status核对目标日期，填写plan.version。当天无计划时新建填0。")
        SubjectContracts.expect(SubjectContracts.integer(request, "expected_version") == current, "expected_version", "STALE_VERSION",
            "计划版本已变化，先free_status读取目标日期的最新安排和plan.version，核对变动后再提交。")
    }

    fun plan(c: JSONObject, request: JSONObject, old: JSONObject?, now: Long): JSONObject {
        checkPlanVersion(request, old?.getInt("version") ?: 0)
        val date = LocalDate.parse(request.getString("date"))
        val w = window(c, date)
        require(w.end > now) { "不能给已结束的自由时间新排活动" }
        val items = request.getJSONArray("items")
        val ids = mutableSetOf<String>()
        val normalized = mutableListOf<JSONObject>()
        for (i in 0 until items.length()) {
            val a = items.getJSONObject(i)
            SubjectContracts.fields(a, setOf("id", "start", "end", "activity", "goal", "targets", "checks", "author", "message", "reservation_source"))
            val id = SubjectContracts.text(a, "id", 100)
            require(ids.add(id)) { "items[$i].id重复" }
            require(a.getString("activity") in activities) { "items[$i].activity未知；可用other并说明具体打算" }
            SubjectContracts.text(a, "goal")
            val start = a.getLong("start")
            val end = a.getLong("end")
            val previous = old?.optJSONArray("items")?.objects()?.firstOrNull { it.getString("id") == id }
            if (previous != null && (previous.getString("activity") == "wander" || a.getString("activity") == "wander")) {
                require(previous.getString("activity") == a.getString("activity")) { "不能把其他安排改成漫游或替换漫游，请另建活动" }
                require(editableAppointment(previous, now) && start > now) { "漫游已启动或结束，进行中只能用 free_edit 调整结束时间或停止" }
            }
            val unchangedLegacyTime = previous != null && start == previous.getLong("start") && end == previous.getLong("end")
            require(start < end && ((start >= w.start && end <= w.end) || unchangedLegacyTime)) { "items[$i]必须在所选日期内，start/end为毫秒时间戳；跨日的新安排请分日提交" }
            require(end > now || previous != null) { "不能新建已经过期的时段" }
            val checks = a.optJSONArray("checks") ?: JSONArray()
            val checkTimes = (0 until checks.length()).map { checks.getLong(it) }
            require(checkTimes.distinct().size == checkTimes.size && checkTimes.all { it > start && it < end }) { "checks须为时段内不重复的毫秒时间；不需要防退回时传空数组" }
            val selected = a.optJSONArray("targets") ?: JSONArray()
            val selectedTargets = (0 until selected.length()).map { selected.getString(it) }
            require(selectedTargets.distinct().size == selectedTargets.size && selectedTargets.all { it in targets }) { "targets须从free_status菜单选择，可多选" }
            require(a.getString("activity") != "review" || selectedTargets.isNotEmpty()) { "回顾整理须明确选择targets，不能只写笼统的整理" }
            val result = JSONObject(a.toString()).put("checks", checks).put("targets", selected)
            if (previous != null) {
                // Decisions and checkpoints survive schedule edits. A new time is not a new task.
                for (key in listOf("status", "progress", "notice_keys", "started", "review_results", "activity_ids", "author", "message", "failure", "failure_at", "failure_pending", "reservation_source", "repeat_date", "pause_reason", "recovery_root", "recovery_attempt", "recovery_previous", "recovered_by", "manual_resume_requested", "manual_resume_by", "original_goal", "original_message", "last_edited_by", "last_edited_at", "user_comment_count", "annotation_thread", "surprise", "locked", "seal_id"))
                    if (previous.has(key)) result.put(key, previous.get(key))
                require(previous.optString("status") !in terminal ||
                    listOf("start", "end", "activity", "goal", "targets").all { result.opt(it)?.toString() == previous.opt(it)?.toString() }) {
                    "已完成或取消的活动保留原记录；新决定请用新id"
                }
                if (previous.getString("activity") != a.getString("activity") || previous.getJSONArray("targets").toString() != selected.toString()) {
                    require(previous.optString("status", "planned") == "planned") { "已开始活动改变范围请另建id，保留原进度" }
                }
            } else result.put("status", "planned").put("notice_keys", JSONArray())
            normalized += result
        }
        // Omitted items are not deleted: cancellation is an explicit, reviewable choice.
        old?.optJSONArray("items")?.objects()?.filter { it.getString("id") !in ids }?.forEach {
            // Incremental additions never erase omitted activities.
            normalized += it
        }
        validateCapacity(normalized)
        val oldOrder = old?.optJSONArray("items")?.objects().orEmpty().mapIndexed { index, item -> item.getString("id") to index }.toMap()
        val ordered = normalized.sortedWith(compareBy<JSONObject> { it.getLong("start") }.thenBy { oldOrder[it.getString("id")] ?: Int.MAX_VALUE })
        return (old ?: JSONObject().put("id", w.date).put("parent", "calendar"))
            .put("date", w.date).put("window_start", w.start).put("window_end", w.end).put("zone", c.getString("zone"))
            .put("items", JSONArray(ordered)).put("updated_at", now)
    }

    fun validateCapacity(items: List<JSONObject>, changed: JSONObject? = null) {
        val active = items.filter { it.getString("status") !in setOf("cancelled", "declined") }
        for (a in active) require(active.none { b -> a !== b &&
            (a.getString("activity") == "sleep" || b.getString("activity") == "sleep") &&
            a.optString("author") != "user" && b.optString("author") != "user" &&
            a.getLong("start") < b.getLong("end") && b.getLong("start") < a.getLong("end") }) { "睡眠与其他活动不能重叠" }
        // Count occupied cells, not just simultaneous instants. Disjoint minutes in a
        // quarter-hour are still two reservations, and completed work still counts.
        val cells = mutableMapOf<Long, Int>()
        for (item in active) {
            val first = Math.floorDiv(item.getLong("start"), GRID_MINUTES * 60_000L)
            val last = Math.floorDiv(item.getLong("end") - 1, GRID_MINUTES * 60_000L)
            for (cell in first..last) {
                val count = (cells[cell] ?: 0) + 1
                require(count <= GRID_CAPACITY) { "15分钟格子已满，最多两件事；已有安排未覆盖，请另选时间" }
                cells[cell] = count
            }
        }
        // Older hand-entered slots shared the ordinary two-place grid. Never reject their
        // previously valid overlap when saving an unrelated change.
        for (wander in active.filter { it.getString("activity") == "wander" }) {
            if (wander !== changed && wander.optString("reservation_source") == "calendar") continue
            require(active.none { other -> other !== wander && other.getLong("start") < wander.getLong("end") &&
                wander.getLong("start") < other.getLong("end") }) { "漫游需要连续空档，不能和其他安排重叠" }
        }
    }

    fun latestActivity(item: JSONObject): String? = item.optJSONArray("activity_ids")
        ?.takeIf { it.length() > 0 }?.let { it.getString(it.length() - 1) }

    // Slot IDs may themselves contain colons and strings like ":check".
    // Parse the dispatch suffix, never the longest ID prefix in a later plan.
    private val noticeSuffix = Regex(""":(?:start|(?:check|end):-?\d+|(?:recover|work):\d+:\d+)$""")

    fun triggerSlot(key: String): String? = noticeSuffix.find(key)?.let { key.substring(0, it.range.first) }

    fun progress(plan: JSONObject, a: JSONObject, evidence: ReviewEvidence? = null, receipt: (String) -> JSONObject?): JSONObject {
        checkPlanVersion(a, plan.getInt("version"))
        val item = plan.getJSONArray("items").objects().firstOrNull { it.getString("id") == a.getString("slot_id") }
            ?: error("slot_id不存在")
        require(item.getString("status") !in terminal) { "该活动已结束；新安排使用新id" }
        val status = a.getString("status")
        SubjectContracts.expect(status in setOf("working", "paused", "completed", "cancelled", "declined"),
            "status", "ENUM_VALUE", "status: working|paused|completed|cancelled|declined")
        val note = SubjectContracts.text(a, "note")
        if (status == "working") {
            require(plan.getJSONArray("items").objects().none { it.getString("id") != item.getString("id") && it.optString("status") == "working" }) {
                "一次只能推进一件事，请先保存并暂停当前活动"
            }
        }
        val submitted = if (a.has("review_results")) a.getJSONArray("review_results") else null
        if (status == "completed" && item.getString("activity") == "review") {
            val results = (submitted ?: item.optJSONArray("review_results"))?.objects().orEmpty()
            val selected = item.getJSONArray("targets").let { (0 until it.length()).map(it::getString) }
            SubjectContracts.expect(results.map { it.getString("target") }.toSet() == selected.toSet() && results.size == selected.size,
                "review_results", "MISSING_TARGET", "每个选中范围须有一份review_results，不能只看完就标整理完成")
            results.forEach { r ->
                SubjectContracts.text(r, "reviewed")
                SubjectContracts.text(r, "reason")
                require(r.getString("organization") in setOf("changed", "not_needed")) { "organization: changed|not_needed；后者须在reason说明已整理、不必动或保留原样的理由" }
                if (r.getString("organization") == "changed") {
                    val ids = r.optJSONArray("action_ids") ?: JSONArray()
                    val records = r.optJSONArray("record_refs") ?: JSONArray()
                    require(ids.length() + records.length() > 0) { "changed须关联实际整理操作action_ids或已采用内部变更record_refs；只读不算整理" }
                    val target = r.getString("target")
                    records.objects().forEach { ref ->
                        requireNotNull(evidence) { "请核对本次活动的记录和版本" }.checkRecord(item, target, ref)
                    }
                    for (i in 0 until ids.length()) {
                        val action = requireNotNull(receipt(ids.getString(i))) { "整理回执不存在：${ids.getString(i)}" }
                        require(action.optString("status") == "completed" && action.optJSONObject("receipt")?.optBoolean("success") == true) { "整理操作没有成功回执" }
                        val request = requireNotNull(action.optJSONObject("request")) { "请引用可核对操作的整理回执" }
                        val tool = request.optString("tool")
                        val parameters = request.optJSONArray("parameters")?.objects().orEmpty()
                        fun parameter(key: String) = parameters.firstOrNull { it.optString("name") == key }?.optString("value")
                        val operation = parameter("action")
                        require(tool.isNotBlank() && !request.optBoolean("sealed") && !SubjectActions.isReadOnly(tool, operation, parameter("level")) &&
                            tool !in setOf("companion_internal_state", "human_thought_chain", "phone_awareness", "software_awareness", "companion_schedule") &&
                            !(tool == "companion_life" && operation in setOf("activity", "free_progress", "runtime_wait", "free_config", "ack"))) {
                            "纯读取工具、设置或活动进度不能作为整理操作；保存索引、分类、关联或改稿后引用其回执"
                        }
                        requireNotNull(evidence) { "请核对本次活动和回执" }.checkAction(item, target, ids.getString(i), action)
                    }
                }
                require(r.getString("refinement") in setOf("none", "formed")) { "refinement: none|formed；不强制产出精华" }
                if (r.getString("refinement") == "formed") SubjectContracts.text(r, "insight")
            }
        }
        if (submitted != null) item.put("review_results", submitted)
        item.put("status", status).put("progress", note).put("failure_pending", false)
            .put("pause_reason", if (status == "paused") "explicit" else "")
        if (status in setOf("paused", "cancelled", "declined", "completed")) {
            item.remove("manual_resume_requested")
            item.remove("manual_resume_by")
            for (key in listOf("pending_notice", "pending_invitation"))
                if (plan.optJSONObject(key)?.optString("slot_id") == item.getString("id")) plan.remove(key)
        }
        return plan
    }

    fun due(plan: JSONObject, now: Long, invitationsOnly: Boolean = false, wanderEnabled: Boolean = true): Notice? {
        for (item in plan.getJSONArray("items").objects().sortedBy { it.getLong("start") }) {
            if (CalendarSurprises.locked(item)) continue
            if (item.optString("activity") == "wander" && (!wanderEnabled || now >= item.getLong("end"))) continue
            if (invitationsOnly && (item.optString("author") != "user" || now >= item.getLong("end"))) continue
            if (item.getString("status") in terminal || item.getString("status") in setOf("paused", "failed")) continue
            val start = item.getLong("start"); val end = item.getLong("end")
            if (now < start) continue
            if (!invitationsOnly && now < end && plan.getJSONArray("items").objects().any { other ->
                other.getString("id") != item.getString("id") && other.optString("status") == "working" && now < other.getLong("end")
            }) continue
            val seen = item.getJSONArray("notice_keys")
            val seenKeys = (0 until seen.length()).map(seen::getString).toSet()
            val key = when {
                now >= end -> "end:$end"
                !item.optBoolean("started") -> "start"
                else -> item.getJSONArray("checks").let { times ->
                    (0 until times.length()).map(times::getLong).filter { it <= now }.maxOrNull()?.let { "check:$it" }
                }
            } ?: continue
            if (key in seenKeys) continue
            // Coalesce overdue checks, never replay all missed reminders after a restart.
            if (key == "start") {
                item.put("started", true)
                item.getJSONArray("checks").let { times -> for (i in 0 until times.length())
                    if (times.getLong(i) <= now && "check:${times.getLong(i)}" !in seenKeys) seen.put("check:${times.getLong(i)}") }
            }
            seen.put(key)
            if (now >= end) item.put("status", "paused").put("pause_reason", "time_expired")
            val phase = when { now >= end -> "时段结束，系统已暂停并保留进度。不得继续执行原活动或自动顺延后面的安排；处理当下安排后再决定另约、取消或放弃，未完成不能写成已完成。"
                key == "start" -> "时间表的活动到点了。同一格最多两件，先读计划选择先后，一次只做一件；可以拒绝或保持安静。" else -> "这是你自己选定的续接提醒；先核对进度与真实回执，再继续，不能重放已执行操作。" }
            return Notice("${plan.getString("date")}:${item.getString("id")}:$key", phase +
                " 安排者=${item.optString("author", "assistant")}，叫醒留言=${item.optString("message")}。活动=${item.getString("activity")}，slot_id=${item.getString("id")}，目标=${item.getString("goal")}；" +
                "用 companion_life action=free_status details={\"date\":\"${plan.getString("date")}\"} 取得最新计划版本和进度。" +
                when (item.getString("activity")) {
                    "wander" -> "可以安静结束，不需要成果或总结。想在时段内接着逛，用 free_progress working 留下新的念头。"
                    "sleep" -> "睡不睡仍由你决定。若现在睡，正常报告采用rest mode=sleep，按当前触发方式使用dream_plan；只安排睡眠，无须预写梦。"
                    else -> "可以改变安排，也可以在过程中给园园留言。开始/阶段进度/完成请free_progress保存；一次模型回复结束不表示整个活动完成。"
                }, item.getString("id"))
        }
        return null
    }

    fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

    val menu = """
        这是统一时间表：默认一天96格，每格15分钟，每格最多两件事，串行处理。可自选具体时长跨格；新增不覆盖旧事。空白时段可以自由安排或什么都不做。用户安排会附原留言，不代表你答应，可declined拒绝。已占时间不得做无关活动；先明确暂停、取消或改期。到点未完成保留进度并暂停，不能自动顺延。预测检查等当前安排结束再处理；用户消息沿原回复/短句留言继续机制。
        explore 探索：学习、查资料、浏览网站、延续书房研究或开新方向；用现有搜索/浏览和companion_reading保存实际来源与进度。
        review 回顾→整理→可能提炼：必须再选targets，可多选。memory本地/外置记忆（先看人工设置的OB位置，未设置先请园园指定，不能猜）；diary日记；reading书房阅读/写作；files资料；context实际上下文；summary摘要；todos待办；personality人格/自我/价值/偏好；relationships关系；directions目的/目标/决心/野心；internal_state驱力/需要/情绪/情感/感受及关联；dreams梦与醒后余韵；essence精华角。
        上下文/摘要只回看本轮实际提供或工具成功取回的部分，未提供不能声称已读；要看原文就按现有入口取回。
        回顾是实际查看选中材料；整理是归类、补索引、建立关联、核对版本、合并确实重复的内容、调整待办或改稿，不要求压缩或删除原文。不能只看过就说整理完。已整理好、无需改动、想保留原样，可以organization=not_needed并写具体理由；否则须有实际整理操作及成功回执。新理解保留来源；过去原话不能被后来理解改写。提炼是说明从中学到什么，没有值得提炼的可refinement=none，不凑精华。人格等仍走原候选/采用流程，不能绕过已有权威状态。
        diary 写自己的日记；write 在书房写作、续写、改稿、批注；sleep 睡觉，采用rest mode=sleep后按当前触发方式决定梦境；wander 无目的漫游与未解念头，随兴趣走，不要求成果。想接着逛可以用 free_progress working 留下新进度，结束用 completed 或 cancelled；到期不补做。other 其他自己想做的事，说明目标。
        安排与内在状态双向承接：白天新经历、情绪、驱力、需要、关系或新认识可以让你重新考虑计划，保持/修改/暂停/结束都由你决定。用free_status读取真实现版本，free_plan或free_progress落实变化；可用既有__operit_action关联实际已读的决定、经验或状态来源，不只在回复里说改了。执行后核对真实工具回执，用已有action_feedback、life、episodes、inner、unions承接感触、方法、兴趣和状态变化；技术成功不等于满意，也不强制成长。新的理解随后可参与另一次计划与自主活动，未取得的结果不能编造。正常请求会获得一条有界相关计划索引，不带整晚历史；原状态与反馈仍使用同一个材料预算。你不必为了计划硬改情绪，也不必因情绪变化就改计划。
        所有活动都可以给园园留言/发消息，你不是只能埋头做这一项。使用实际可用的工具与权限；工具未连接就如实记录限制，不能编造完成。
        每个时段可自选 checks。超过90分钟的原活动如要继续，每轮结束前用 free_progress 保存 status=working 和 note，写清新增进度、回执编号与下一步。进度有变化才分轮继续，有自定检查点按检查点，无检查点约3分钟后等空闲。没有新进展不要改写旧话刷次数。完成填 completed，主动暂停填 paused。异常或无进展时限量补做，同一错误再次发生停止自动补做。明确暂停、拒绝或取消不会自动恢复。临近结束不再发新续接请求；过期任务只在空档补做，不挤占后续安排。free_status计划中的activity_ids关联实际活动过程；先用companion_life activities按id核对，再按activity_part/action取真实回执；有索引不代表执行成功。计划与进度可靠保存后才算已预约；按需分页读取材料，不把全部记忆或菜单堆进每轮上下文。
    """.trimIndent()
    val help = """
        companion_life 自由时间操作（details为JSON）：
        free_status: {date?:YYYY-MM-DD}读取配置、本日/下一窗口计划及菜单；free_history用offset分页计划索引。
        free_config: {expected_version,enabled,start:"HH:mm",end:"HH:mm",zone:"Asia/Shanghai",sleep_time?:"HH:mm或空",fatigue_episode?:"实际疲劳事件ID或空",fatigue_threshold?:非负强度}。仅设置自己的安排；OB位置由园园在页面人工设定，不可替填。默认全天可安排，start=end=00:00表示全天；旧自选时段保留，可明确改成全天。
        free_plan: {date,expected_version:无计划用0,items:[{id,start:毫秒,end:毫秒,activity:"explore|review|diary|write|sleep|wander|other",goal,targets:[],checks:[毫秒]}]}。增量添加或按id修改，省略的旧活动完整保留，每15分钟格最多两件。取消先free_progress。睡眠与清醒整理不能重叠，可先整理后睡。
        ${CalendarSurprises.INSTRUCTIONS}
        漫游权限见 wander。free_plan 也可单独传 {date,expected_version,wander:"random"或"now",minutes?:1到1440}，在所选日随机排连续空档或今天立即开始，省略时长沿用用户设置。指定时段用 items 的 activity="wander"，重复用 free_repeat_save 的 rule.activity="wander"。双方均可调整或取消漫游，开始后只可 free_edit 保持 start 调整 end（重复用 occurrence），或 free_progress 停止；不能挤占其他安排。
        free_progress: {date,expected_version,slot_id,status:"working|paused|completed|cancelled|declined",note,review_results?:[{target,reviewed:"实际看了什么",organization:"changed|not_needed",reason,action_ids:[实际整理操作ID],record_refs?:[{kind:"inner|episode|experience|direction|union|dream_understanding",id,version}],refinement:"none|formed",insight?:提炼}]}。暂停/取消后不自动恢复，继续须free_progress working；时段外继续另排。changed逐项目核对本时段activity_ids对应的私域写入回执或已采用变更，目标和版本须相符。历史可作依据，读取、未知结果或无关操作不能登记为新改动。本轮未采用的报告不能提前冒充已保存，等采用后再续接登记。not_needed说明理由即可，不由程序评判理由是否重要。
        sleep_choice: {choice:"decline|defer|sleep",note,until?:延迟到的毫秒}。不想睡可拒绝，defer只约这一次；sleep仍须正常报告采用rest，不伪造睡眠。
        essence_get用offset按1200字符读草稿/当前精华；essence_save: {expected_version,text,source_actions?:[实际读过来源的操作ID],source_records?:[{kind:"inner|episode|experience|direction|union|dream_understanding",id,version}]}保存可修改草稿（两种来源至少一种，可引用已经形成的理解，不能冒称本轮尚未采用的记录已存在）；essence_confirm:{expected_version,confirmed:true}明确确认精华，进入下一轮统一材料预算。精华全文总预算384 token，过长时保留草稿并提示重新提炼，不能静默截断；空草稿确认可停用当前精华，旧版用companion_internal_state get section=category_versions id=private_time_essence:current分页查。精华不是人格改写入口。
    """.trimIndent()
}
