package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** Per conversation request, including tool continuations. Read calls cannot reset it. */
internal class SubjectSubmissionRetryBudget {
    private val failures=mutableMapOf<String,Int>()
    fun rejected(feedback: JSONObject): Boolean {
        if(feedback.optBoolean("stop_repair")) return true
        val key=feedback.optString("retry_key")
        if(key.isBlank()) return false
        val count=(failures[key] ?: 0)+1
        failures[key]=count
        return count>=3
    }
}
