package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.core.companion.AssistantRoom
import com.ai.assistance.operit.core.companion.ReadingRoom
import com.ai.assistance.operit.core.companion.RoomRecordPolicy
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Local, editable heads only. Downloaded page bodies, archived versions,
 * subscriptions' addresses, URLs and chat evidence are not author narration. */
internal class RoomYearSource(
    context: Context, private val role: String, private val profile: String, generation: Long
) : YearSource {
    private val space = "${profile.length}:$profile:$generation"
    private val binding = "$role\u0000$space"
    private val room = AssistantRoom(context, role)
    private val reading = ReadingRoom(context, role)
    override val prefix = "room:"

    override suspend fun fields(): List<YearReview.Field> {
        val result = mutableListOf<YearReview.Field>()
        val visited = mutableSetOf<String>()
        val labels = mapOf("title" to "标题", "text" to "正文", "progress" to "学习进度",
            "summary" to "来源摘要副本", "note" to "助手随记", "user_note" to "我的批注")
        fun collect(kind: String, row: JSONObject) {
            val id = row.getString("id")
            val record = "$prefix$kind:$id"
            if (!visited.add(record)) return
            val group = when (kind) { "diary" -> "日记"; "source" -> "关注来源"; else -> "阅读资料" }
            val date = if (kind == "diary") LocalDate.parse(row.getString("date")) else null
            for (field in RoomRecordPolicy.fields.getValue(kind)) {
                if (row.optString(field).isBlank()) continue
                val original = RoomRecordPolicy.snapshot(row, kind, field, binding)
                val label = "$group · ${row.optString("title").take(40)} · ${labels.getValue(field)}"
                val stamp = when (field) {
                    "user_note" -> row.optLong("user_note_at")
                    "note" -> row.optLong("ai_note_at")
                    "progress" -> row.optLong("progress_at")
                    else -> 0L
                }
                val written = if (stamp > 0) Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()).toLocalDate() else date
                result += YearReview.Field(record, field, label, original, CalendarYears.Context(CalendarYears.Source.PROSE, written))
            }
        }
        for (row in room.diaries()) {
            currentCoroutineContext().ensureActive()
            collect("diary", room.yearDiary(row.getString("id")))
        }
        for (tab in listOf("source", "queue", "history", "retained")) {
            val kind = if (tab == "source") "source" else "entry"
            var offset = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val page = if (kind == "source") reading.sourcePage(offset) else reading.entryPage(tab, offset)
                val items = page.getJSONArray("items")
                for (i in 0 until items.length()) {
                    currentCoroutineContext().ensureActive()
                    val record = reading.yearRecord(kind, items.getJSONObject(i).getString("id")) ?: continue
                    collect(kind, record)
                }
                if (page.isNull("next_offset")) break
                offset = page.getInt("next_offset").also { check(it > offset) }
            }
        }
        return result
    }

    override suspend fun compareAndSet(revision: YearRevisionJournal.Revision, expected: YearRevisionJournal.Snapshot,
                                       replacement: String, mutationId: String): String? {
        if (revision.roleId != role || revision.spaceId != space || !revision.recordId.startsWith(prefix)) return null
        val key = revision.recordId.removePrefix(prefix).split(':')
        if (key.size != 2 || key[1].isBlank() || revision.field !in RoomRecordPolicy.fields[key[0]].orEmpty()) return null
        val (kind, id) = key
        if (replacement.length > RoomRecordPolicy.yearLimit(kind, revision.field)) return null
        return if (kind == "diary") room.reviseDiary(id, revision.field, binding, expected, replacement, mutationId)
            else reading.reviseReading(kind, id, revision.field, binding, expected, replacement, mutationId)
    }
}
