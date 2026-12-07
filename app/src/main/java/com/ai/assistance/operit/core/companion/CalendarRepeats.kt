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
        check(AssistantScope.callerId() == null) { "重复留言由用户设置" }
        val rule = JSONObject(input.toString())
        CalendarRepeatPolicy.validate(rule)
        val id = rule.optString("id").ifBlank { UUID.randomUUID().toString() }
        val old = read(role)
        require(old.getInt("version") == expected) { "重复安排已变化，请刷新" }
        val prior = old.getJSONArray("rules").objects().firstOrNull { it.getString("id") == id }
        require(prior != null || old.getJSONArray("rules").length() < 32) { "最多保留32条重复安排，请先删除不用的规则" }
        rule.put("id", id).put("revision", (prior?.getInt("revision") ?: 0) + 1).put("created_at", now)
        val next = CalendarRepeatPolicy.occurrence(rule, CalendarRepeatPolicy.date(rule, now), true)
        require(next != null && CalendarRepeatPolicy.end(rule, next) > now ||
            CalendarRepeatPolicy.occurrence(rule, CalendarRepeatPolicy.date(rule, now).plusDays(1), true) != null) { "规则没有未来的安排" }
        val result = store.activityWrite(role, "calendar_repeats", "current", "settings") { current ->
            require((current?.getInt("version") ?: 0) == expected) { "重复安排已变化，请刷新" }
            JSONObject().put("id", "current").put("parent", "settings")
                .put("rules", JSONArray(old.getJSONArray("rules").objects().filter { it.getString("id") != id } + rule))
        }
        // Generation changes are durable first. Reconciliation cancels only future, unstarted
        // old occurrences, also after a process death between these writes.
        prepare(role, now)
        result
    }

    fun remove(role: String, expected: Int, id: String, now: Long = System.currentTimeMillis()) = synchronized(PrivateTime::class.java) {
        check(AssistantScope.callerId() == null) { "重复留言由用户设置" }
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
            cursor.optJSONObject("next")?.let { ref ->
                time.updateItem(role, ref.getString("date"), ref.getString("id")) { item ->
                    if (PrivateTimePolicy.editableAppointment(item, now)) item.put("status", "cancelled").put("progress", "用户修改或删除了后续重复安排")
                }
            }
            store.activityWrite(role, "calendar_repeat_cursor", cursor.getString("id"), "closed") {
                requireNotNull(it).put("parent", "closed")
            }
        }
        for (rule in rules) {
            val source = "repeat:${rule.getString("id")}:${rule.getInt("revision")}"
            val cursor = store.activityRead(role, "calendar_repeat_cursor", source)
                ?: JSONObject().put("id", source).put("parent", "active")
            val today = CalendarRepeatPolicy.date(rule, now)
            val latest = CalendarRepeatPolicy.occurrence(rule, today, false)?.let {
                if (CalendarRepeatPolicy.end(rule, it) <= now) it else CalendarRepeatPolicy.occurrence(rule, it.minusDays(1), false)
            }
            if (latest != null && CalendarRepeatPolicy.start(rule, latest) >= rule.getLong("created_at") &&
                cursor.optString("missed_through") < latest.toString()) {
                val item = CalendarRepeatPolicy.item(rule, latest)
                val existing = time.planItem(role, latest.toString(), item.getString("id"))
                if (existing == null) CalendarRecovery(context).missed(role, latest.toString(), item, source)
                cursor.put("missed_through", latest.toString())
            }
            val next = CalendarRepeatPolicy.occurrence(rule, today, true)?.let {
                if (CalendarRepeatPolicy.end(rule, it) > now) it else CalendarRepeatPolicy.occurrence(rule, it.plusDays(1), true)
            }
            if (next != null) {
                val item = CalendarRepeatPolicy.item(rule, next)
                if (time.planItem(role, next.toString(), item.getString("id")) == null) {
                    try {
                        time.savePlan(role, JSONObject().put("date", next.toString())
                            .put("expected_version", time.status(role, next.toString(), false).optJSONObject("plan")?.optInt("version") ?: 0)
                            .put("items", JSONArray().put(item)), manual = true, source = source)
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
