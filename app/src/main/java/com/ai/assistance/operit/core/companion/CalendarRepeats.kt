package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

/** Rules and cursors share the existing archive; materialized occurrences use PrivateTime. */
internal class CalendarRepeats(private val context: Context) {
    private val store = CompanionStore(context)
    fun read(role: String): JSONObject = store.activityRead(role, "calendar_repeats", "current")
        ?: JSONObject().put("version", 0).put("rules", JSONArray())

    fun save(role: String, expected: Int, input: JSONObject, now: Long = System.currentTimeMillis()): JSONObject = synchronized(PrivateTime::class.java) {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        val rule = JSONObject(input.toString())
        CalendarRepeatPolicy.validate(rule)
        val id = rule.optString("id").ifBlank { UUID.randomUUID().toString() }
        val old = read(role)
        require(old.getInt("version") == expected) { "重复安排已变化，请刷新" }
        val prior = old.getJSONArray("rules").objects().firstOrNull { it.getString("id") == id }
        if (prior != null) {
            if (!rule.has("activity") && prior.has("activity")) rule.put("activity", prior.getString("activity"))
            require(prior.optString("activity", "other") == rule.optString("activity", "other")) { "不能通过修改重复安排更换活动类型" }
        }
        if (!rule.has("anchor") && prior?.has("anchor") == true && prior.getString("from") == rule.getString("from"))
            rule.put("anchor", prior.getString("anchor"))
        // Caller identity is host-owned. An assistant's plan is never a user message.
        rule.put("author", prior?.optString("author", "user") ?: if (AssistantScope.callerId() == null) "user" else "assistant")
        if (AssistantScope.callerId() != null && prior != null && rule.getString("author") == "user")
            require(rule.getString("message") == prior.getString("message")) { "改期须保留用户原留言；自己的新内容请另建助手安排" }
        require(prior != null || old.getJSONArray("rules").length() < 32) { "最多保留32条重复安排，请先删除不用的规则" }
        rule.put("id", id).put("revision", (prior?.getInt("revision") ?: 0) + 1).put("created_at", now)
        val next = CalendarRepeatPolicy.occurrence(rule, CalendarRepeatPolicy.date(rule, now), true)?.let {
            if (CalendarRepeatPolicy.end(rule, it) > now) it else CalendarRepeatPolicy.occurrence(rule, it.plusDays(1), true)
        }
        requireNotNull(next) { "规则没有未来的安排" }
        val result = store.activityTransaction(role) { archive ->
            val config = requireNotNull(archive.categoryRow("private_time_config", "current")) { "先设置时间表" }
            require(rule.getString("zone") == config.getString("zone")) { "重复安排时区须与时间表相同" }
            val wander = rule.optString("activity") == "wander"
            if (wander) {
                require(config.getBoolean("enabled")) { "请先启用时间表" }
                val options = WanderSettings.read(context, role)
                val assistant = AssistantScope.callerId() != null
                WanderCalendar.requireScheduling(options, assistant)
                fun length(r: JSONObject) = CalendarRepeatPolicy.end(r, next) - CalendarRepeatPolicy.start(r, next)
                WanderCalendar.checkLength(options, length(rule), prior?.let(::length), assistant)
            }
            if (prior != null || wander) {
                // A rejected edit must not cancel the existing generation. Validate a new wander
                // before saving too, since it needs an empty gap, not a second place in a cell.
                val oldSource = prior?.let { "repeat:${it.getString("id")}:${it.getInt("revision")}" }
                fun retained(item: JSONObject) = item.optString("reservation_source") != oldSource || !PrivateTimePolicy.editableAppointment(item, now)
                val current = archive.categoryRow("private_time_plan", next.toString())?.let { p ->
                    JSONObject(p.toString()).put("items", JSONArray(p.getJSONArray("items").objects().filter(::retained)))
                }
                val candidate = CalendarRepeatPolicy.item(rule, next).put("author", rule.getString("author"))
                if (rule.getString("author") != "user") candidate.remove("message")
                val preview = PrivateTimePolicy.plan(JSONObject(config.toString()).put("start", "00:00").put("end", "00:00"),
                    JSONObject().put("date", next.toString()).put("expected_version", current?.getInt("version") ?: 0)
                        .put("items", JSONArray().put(candidate)), current, now)
                val neighbors = listOf(next.minusDays(1), next.plusDays(1)).flatMap { date ->
                    archive.categoryRow("private_time_plan", date.toString())?.getJSONArray("items")?.objects().orEmpty().filter(::retained)
                }
                val items = preview.getJSONArray("items").objects()
                val otherRules = old.getJSONArray("rules").objects().filter { it.getString("id") != id }
                WanderCalendarPolicy.validate(items + neighbors, WanderCalendarPolicy.project(next, otherRules, items))
            }
            archive.activityWrite("calendar_repeats", "current", "settings") { current ->
                require((current?.getInt("version") ?: 0) == expected) { "重复安排已变化，请刷新" }
                JSONObject().put("id", "current").put("parent", "settings")
                    .put("rules", JSONArray(old.getJSONArray("rules").objects().filter { it.getString("id") != id } + rule))
            }
        }
        // Generation changes are durable first. Reconciliation cancels only future, unstarted
        // old occurrences, also after a process death between these writes.
        prepare(role, now)
        result
    }

    fun remove(role: String, expected: Int, id: String, now: Long = System.currentTimeMillis()) = synchronized(PrivateTime::class.java) {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        store.activityWrite(role, "calendar_repeats", "current", "settings") { current ->
            requireNotNull(current)
            require(current.getInt("version") == expected) { "重复安排已变化，请刷新" }
            current.put("rules", JSONArray(current.getJSONArray("rules").objects().filter { it.getString("id") != id }))
        }
        prepare(role, now)
    }

    fun prepare(role: String, now: Long): Unit = synchronized(PrivateTime::class.java) {
        val time = PrivateTime(context)
        if (!time.unified(role)) return
        val rules = read(role).getJSONArray("rules").objects()
        val generations = rules.map { "repeat:${it.getString("id")}:${it.getInt("revision")}" }.toSet()
        var offset = 0
        val cursors = mutableListOf<JSONObject>()
        do {
            val page = store.activityPage(role, "calendar_repeat_cursor", "active", offset)
            cursors += page.take(8)
            offset += 8
        } while (page.size > 8)
        for (cursor in cursors.filter { it.getString("id") !in generations }) {
            (listOfNotNull(cursor.optJSONObject("next")) + cursor.optJSONArray("moves")?.objects().orEmpty()).forEach { ref ->
                time.updateItem(role, ref.getString("date"), ref.getString("id")) { item ->
                    if (PrivateTimePolicy.editableAppointment(item, now)) item.put("status", "cancelled").put("progress", "后续重复安排已修改或删除")
                }
            }
            store.activityWrite(role, "calendar_repeat_cursor", cursor.getString("id"), "closed") {
                requireNotNull(it).put("parent", "closed")
            }
        }
        val wanderEnabled by lazy { WanderSettings.read(context, role).enabled }
        for (rule in rules) {
            if (rule.optString("activity") == "wander" && !wanderEnabled) continue
            val source = "repeat:${rule.getString("id")}:${rule.getInt("revision")}"
            val cursor = store.activityRead(role, "calendar_repeat_cursor", source)
                ?: JSONObject().put("id", source).put("parent", "active")
            cursor.optJSONArray("moves")?.let { moves ->
                cursor.put("moves", JSONArray(moves.objects().filter { ref ->
                    time.planItem(role, ref.getString("date"), ref.getString("id"))?.let {
                        PrivateTimePolicy.editableAppointment(it, now)
                    } == true
                }))
            }
            val today = CalendarRepeatPolicy.date(rule, now)
            val latest = CalendarRepeatPolicy.occurrence(rule, today, false)?.let {
                if (CalendarRepeatPolicy.end(rule, it) <= now) it else CalendarRepeatPolicy.occurrence(rule, it.minusDays(1), false)
            }
            if (rule.optString("activity") != "wander" && latest != null && CalendarRepeatPolicy.start(rule, latest) >= rule.getLong("created_at") &&
                cursor.optString("missed_through") < latest.toString()) {
                val item = CalendarRepeatPolicy.item(rule, latest).put("author", rule.optString("author", "user"))
                if (item.getString("author") != "user") item.remove("message")
                val existing = time.planItem(role, latest.toString(), item.getString("id"))
                if (existing == null) CalendarRecovery(context).missed(role, latest.toString(), item, source)
                cursor.put("missed_through", latest.toString())
            }
            val next = CalendarRepeatPolicy.occurrence(rule, today, true)?.let {
                if (CalendarRepeatPolicy.end(rule, it) > now) it else CalendarRepeatPolicy.occurrence(rule, it.plusDays(1), true)
            }
            if (next != null) {
                val item = CalendarRepeatPolicy.item(rule, next)
                val manual = rule.optString("author", "user") == "user"
                if (!manual) item.remove("message")
                if (time.planItem(role, next.toString(), item.getString("id")) == null) {
                    // A newly corrected interval can be in the future although an older release
                    // already filed a missed ticket. Never replay a used or ambiguous ticket.
                    if (CalendarRepeatPolicy.legacyEnd(rule, next) <= item.getLong("start")) {
                        val ticket = store.activityRead(role, "calendar_recovery", "$next:${item.getString("id")}")
                        if (ticket != null && CalendarRepeatPolicy.correctedMissedEnd(ticket, listOf(rule)) != item.getLong("end")) continue
                    }
                    try {
                        time.savePlan(role, JSONObject().put("date", next.toString())
                            .put("expected_version", time.status(role, next.toString(), false).optJSONObject("plan")?.optInt("version") ?: 0)
                            .put("items", JSONArray().put(item)), manual = manual, source = source)
                        cursor.remove("error")
                    } catch (conflict: IllegalArgumentException) {
                        // Capacity validation never replaces an existing appointment. Keep the rule
                        // and expose its cause; once missed, only this latest occurrence is made up.
                        cursor.put("error", conflict.message.orEmpty())
                    }
                }
                cursor.put("next", JSONObject().put("date", next.toString()).put("id", item.getString("id")))
            }
            if (store.activityRead(role, "calendar_repeat_cursor", source)?.let { JSONObject(it.toString()).apply { remove("version") }.toString() } !=
                JSONObject(cursor.toString()).apply { remove("version") }.toString()) {
                store.activityWrite(role, "calendar_repeat_cursor", source, "active") { cursor }
            }
        }
    }

    fun errors(role: String): List<String> = read(role).getJSONArray("rules").objects().mapNotNull { rule ->
        store.activityRead(role, "calendar_repeat_cursor", "repeat:${rule.getString("id")}:${rule.getInt("revision")}")
            ?.optString("error")?.takeIf { it.isNotBlank() }?.let { rule.getString("message") + "：" + it }
    }
}
