package com.ai.assistance.operit.ui.features.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ai.assistance.operit.core.companion.CalendarActivityReceipt
import com.ai.assistance.operit.ui.features.settings.screens.CalendarOriginalDetails
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarOriginalStatusAndroidTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aStatusOnlyRevisionShowsBothStatesForTheSameAppointment() {
        val role = "synthetic-calendar-role"
        val chat = "synthetic-calendar-chat"
        val date = "2026-12-29"
        val appointment = "synthetic-slot"
        val activity = "synthetic-activity"
        val partId = "synthetic-schedule-part"
        val start = 1_798_502_400_000L
        fun day(version: Int, status: String, locked: Boolean = false) =
            JSONObject().put("owner", role).put("parent", "calendar").put("date", date).put("id", date)
                .put("version", version).put("zone", "Asia/Shanghai")
                .put("items", JSONArray().put(JSONObject().put("id", appointment)
                    .put("reservation_source", "contact").put("activity", "other")
                    .put("goal", "原件的合成目标").put("start", start).put("end", start + 900_000)
                    .put("status", status).put("locked", locked)))
        val saved = CalendarActivityReceipt.reservation(role, day(9, "planned"), appointment, "contact")
            .put("schedule_kind", "contact")
        val head = JSONObject().put("id", activity).put("owner", role).put("parent", "private").put("source_chat", chat)
        val part = JSONObject().put("id", partId).put("owner", role).put("parent", activity).put("source_chat", chat)
            .put("activity_id", activity).put("storage_kind", "activity_part").put("kind", "schedule")
            .put("content", CalendarActivityReceipt.content(role, saved))
        fun resolve(current: JSONObject) = checkNotNull(CalendarActivityReceipt.resolve(role, partId) { kind, id ->
            when (kind to id) {
                "activity" to activity -> head
                "activity_part" to partId -> part
                "private_time_plan" to date -> current
                else -> null
            }
        })

        val receipt = mutableStateOf(resolve(day(10, "working")))
        compose.setContent {
            MaterialTheme { Column { CalendarOriginalDetails(receipt.value) } }
        }
        for ((index, stateAndLabel) in listOf(
            "working" to "进行中", "paused" to "已暂停", "completed" to "已完成", "declined" to "已拒绝",
            "cancelled" to "已取消",
        ).withIndex()) {
            val (state, label) = stateAndLabel
            compose.runOnIdle { receipt.value = resolve(day(10 + index, state)) }
            compose.onNodeWithText("当时保存的预约").assertExists()
            compose.onNodeWithText("状态 · 已安排").assertExists()
            compose.onNodeWithText("当前时间表").assertExists()
            compose.onNodeWithText("状态 · $label").assertExists()
        }
        compose.runOnIdle { receipt.value = resolve(day(16, "working", locked = true)) }
        compose.onNodeWithText("状态 · 已安排").assertExists()
        compose.onNodeWithText("当前时间表").assertDoesNotExist()
        compose.onNodeWithText("状态 · 进行中").assertDoesNotExist()
    }
}
