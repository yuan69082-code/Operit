package com.ai.assistance.operit.core.chronology

import org.json.JSONObject

/** Retain the local-only index policy of already corrected records. */
internal object MemoryYearText {
    const val REASON = "核对日期年份，保留原始依据"
    const val LOCAL_INDEX = "year:local-keywords"
    val operation = Regex("year:[0-9a-f]{64}")

    fun yearPublication(request: JSONObject): Boolean =
        operation.matches(request.optString("operation_id")) && request.optString("reason") == REASON &&
            request.optString("change") == "repair" && request.optString("target_uuid").isNotBlank()
}
