package com.ai.assistance.operit.core.chronology

import android.content.Context
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.LetterYears
import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId

internal class LetterYearSource(context: Context, private val role: String) : YearSource {
    override val prefix = "letters:"
    private val store = CompanionStore(context)
    private val scope = "surprises:$role"

    override suspend fun fields(): List<YearReview.Field> = buildList {
        val rows = store.read(scope).optJSONArray("items") ?: JSONArray()
        val now = System.currentTimeMillis()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val group = if (row.getString("kind") == "draft") "我的草稿" else "信件 · 我的副本"
            // Delivery may have been scheduled months after composition.
            val written = row.optLong("created_at").takeIf { it > 0 }?.let {
                Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
            }
            for (key in listOf("title", "body")) {
                val original = LetterYears.snapshot(role, row, key, now) ?: continue
                val label = group + if (key == "title") " · 标题" else " · 正文"
                add(YearReview.Field(prefix + row.getString("id"), key, label, original,
                    CalendarYears.Context(CalendarYears.Source.PROSE, written)))
            }
        }
    }

    override suspend fun compareAndSet(
        revision: YearRevisionJournal.Revision, expected: YearRevisionJournal.Snapshot,
        replacement: String, mutationId: String
    ): String? {
        require(revision.roleId == role && revision.recordId.startsWith(prefix))
        if (replacement.length > (if (revision.field == "title") 240 else 12000)) return null
        return store.syncLocked(scope) {
            val data = store.read(scope)
            val original = data.toString()
            val result = LetterYears.apply(data, role, revision.recordId.removePrefix(prefix),
                revision.field, System.currentTimeMillis(), expected, replacement, mutationId) ?: return@syncLocked null
            if (data.toString() != original) store.update(scope) { locked ->
                check(locked.toString() == original)
                locked.put("items", data.getJSONArray("items"))
                    .put("letter_year_receipts", data.getJSONObject("letter_year_receipts"))
            }
            result
        }
    }
}
