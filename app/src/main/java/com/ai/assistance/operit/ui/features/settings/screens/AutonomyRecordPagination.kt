package com.ai.assistance.operit.ui.features.settings.screens

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class AutonomyRecordBatch(
    val items: List<JSONObject>,
    val nextOffset: Int?,
)

/**
 * Archive pages are ordered by journal sequence, which can differ from occurrence time.
 * Check a few pages at a time. A page with no matches cannot prove the day was empty.
 */
internal suspend fun readAutonomyRecordBatch(
    start: Long,
    end: Long,
    offset: Int,
    readPage: (Int) -> JSONObject,
): AutonomyRecordBatch {
    val records = mutableListOf<JSONObject>()
    var nextOffset: Int? = offset
    repeat(4) {
        currentCoroutineContext().ensureActive()
        val requested = nextOffset ?: return AutonomyRecordBatch(records, null)
        val page = readPage(requested)
        val rows = page.getJSONArray("items")
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            if (row.optLong("at") in start until end) records.add(row)
        }
        nextOffset = if (page.isNull("next_offset")) null else page.getInt("next_offset").also {
            check(it > requested) { "记录页未前进" }
        }
    }
    return AutonomyRecordBatch(records, nextOffset)
}
