package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SubjectSubmissionFormsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val role = UUID.randomUUID().toString()
    private val date = LocalDate.of(2031, 4, 1)

    private fun form(operation: String, details: JSONObject, id: String? = null): JSONObject {
        val parameters = buildList {
            add(ToolParameter("action", "form"))
            add(ToolParameter("operation", operation))
            add(ToolParameter("details", details.toString()))
            if (id != null) add(ToolParameter("id", id))
        }
        return SubjectSubmissionForms.prepare(context, role, "window", AITool("companion_life", parameters))
    }

    @Test fun existingSlotKeepsItsChecksAndTargetsUntilExplicitlyCleared() {
        val config = JSONObject().put("zone", "UTC").put("start", "00:00").put("end", "00:00")
        val window = PrivateTimePolicy.window(config, date)
        val checks = JSONArray().put(window.start + 90_000)
        val targets = JSONArray().put("diary").put("files")
        val slot = JSONObject().put("id", "reading").put("start", window.start + 60_000)
            .put("end", window.start + 180_000).put("activity", "other").put("goal", "整理资料")
            .put("checks", checks).put("targets", targets)
        val request = JSONObject().put("date", date.toString()).put("expected_version", 0)
            .put("items", JSONArray().put(slot))
        val old = CompanionStore(context).activityWrite(role, "private_time_plan", date.toString(), "calendar") {
            PrivateTimePolicy.plan(config, request, null, window.start)
        }
        val day = JSONObject().put("date", date.toString())
        val result = form("free_plan", day, "reading")
        assertTrue(result.getString("fields").contains("free_edit_content"))
        val edit = result.getJSONObject("template")
        assertEquals(old.getInt("version"), edit.getInt("expected_version"))
        val input = edit.getJSONArray("items").getJSONObject(0)
        input.put("goal", "核对引用")
        val updated = PrivateTimePolicy.plan(config, edit, JSONObject(old.toString()), window.start)
            .getJSONArray("items").getJSONObject(0)
        assertEquals("核对引用", updated.getString("goal"))
        assertEquals(checks.toString(), updated.getJSONArray("checks").toString())
        assertEquals(targets.toString(), updated.getJSONArray("targets").toString())
        input.put("checks", JSONArray()).put("targets", JSONArray())
        val cleared = PrivateTimePolicy.plan(config, edit, JSONObject(old.toString()), window.start)
            .getJSONArray("items").getJSONObject(0)
        assertEquals(0, cleared.getJSONArray("checks").length())
        assertEquals(0, cleared.getJSONArray("targets").length())
    }

    @Test fun eachRepeatFrequencyExposesTheInputsAcceptedByTheSavingContract() {
        val samples = mapOf(
            "weekly" to ("days" to JSONArray().put(2).put(5)),
            "interval" to ("every" to 3),
            "dates" to ("dates" to JSONArray().put(date.toString()))
        )
        for (frequency in listOf("daily", "weekly", "interval", "monthly", "yearly", "dates")) {
            val result = form("free_repeat_save", JSONObject().put("frequency", frequency))
            val rule = result.getJSONObject("template").getJSONObject("rule")
            assertEquals(frequency, rule.getString("frequency"))
            for ((kind, sample) in samples) {
                assertEquals(kind == frequency, rule.has(sample.first))
            }
            rule.put("from", date.toString()).put("start", "10:00").put("end", "11:00")
                .put("zone", "UTC").put("message", "留出读书时间")
            samples[frequency]?.let { (field, sample) -> rule.put(field, sample) }
            CalendarRepeatPolicy.validate(rule)
        }
    }

    @Test fun olderSlotWithoutArraysCanOpenAFormAndAnUnusedIdStillCreatesANewTemplate() {
        val config = JSONObject().put("zone", "UTC").put("start", "00:00").put("end", "00:00")
        val window = PrivateTimePolicy.window(config, date)
        val slot = JSONObject().put("id", "old").put("activity", "other").put("goal", "旧安排")
            .put("start", window.start).put("end", window.end).put("status", "planned")
        CompanionStore(context).activityWrite(role, "private_time_plan", date.toString(), "calendar") {
            JSONObject().put("id", date.toString()).put("date", date.toString()).put("parent", "calendar")
                .put("items", JSONArray().put(slot))
        }
        val day = JSONObject().put("date", date.toString())
        fun first(id: String) = form("free_plan", day, id).getJSONObject("template").getJSONArray("items").getJSONObject(0)
        val old = first("old")
        assertEquals("旧安排", old.getString("goal"))
        assertEquals(0, old.getJSONArray("targets").length())
        assertEquals(0, old.getJSONArray("checks").length())
        val fresh = first("new-id")
        assertEquals("new-id", fresh.getString("id"))
        assertTrue(fresh.isNull("goal"))
    }

    @Test fun openingAnExistingWeeklyRulePreservesItsOriginalChoices() {
        val rule = JSONObject().put("id", "walks").put("from", date.toString()).put("start", "10:00")
            .put("end", "11:00").put("zone", "UTC").put("message", "看看树")
            .put("frequency", "weekly").put("days", JSONArray().put(3).put(6))
            .put("until", date.plusMonths(2).toString()).put("activity", "other")
        val saved = CompanionStore(context).activityWrite(role, "calendar_repeats", "current", "settings") {
            JSONObject().put("id", "current").put("parent", "settings").put("rules", JSONArray().put(rule))
        }
        val template = form("free_repeat_save", JSONObject(), "walks").getJSONObject("template")
        assertEquals(saved.getInt("version"), template.getInt("expected_version"))
        val filled = template.getJSONObject("rule")
        assertEquals(rule.getString("until"), filled.getString("until"))
        assertEquals(rule.getJSONArray("days").toString(), filled.getJSONArray("days").toString())
        CalendarRepeatPolicy.validate(filled)
        val changed = form("free_repeat_save", JSONObject().put("frequency", "interval"), "walks")
            .getJSONObject("template").getJSONObject("rule")
        assertFalse(changed.has("days"))
        assertTrue(changed.has("every") && changed.isNull("every"))
    }
}
