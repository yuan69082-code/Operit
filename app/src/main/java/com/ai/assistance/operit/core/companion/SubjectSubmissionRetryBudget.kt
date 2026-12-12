package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** Field errors are recoverable. Only stop on explicit non-replayable failures. */
internal class SubjectSubmissionRetryBudget {
    fun rejected(feedback: JSONObject): Boolean = feedback.optBoolean("stop_repair")
}
