package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.model.AITool
import org.json.JSONObject

/** Returned to the existing tool continuation, never a second execution of successful work. */
internal object SubjectSubmissionFeedback {
    fun rejected(tool: AITool, failure: Exception): JSONObject {
        val issue=InternalStateReportDiagnostics.issue(failure,"tool_submission")
        val draft=JSONObject()
        tool.parameters.filterNot { it.name.startsWith("__operit_") }.forEach { draft.put(it.name,it.value) }
        val bounded=draft.toString().length<=SubjectContracts.JSON_CHARS
        val details=runCatching { JSONObject(draft.optString("details")) }.getOrNull()
        // Draft reviews have neither a top-level id nor an operation_id. Avoid
        // attaching the same diagnostic key to every unrelated batch.
        val target = if (tool.name == "companion_memory" && draft.optString("action") == "review_decision")
            draft.optString("details")
        else details?.optString("operation_id")?.takeIf(String::isNotBlank) ?: draft.optString("id")
        val retryKey=InnerStructure.hash(tool.name+":"+draft.optString("action")+":"+target)
        val memoryIssue=failure as? com.ai.assistance.operit.core.memory.DailyMemoryContract.Issue
        return JSONObject().put("saved",false).put("field",memoryIssue?.field ?: issue.path).put("rule",memoryIssue?.rule ?: issue.rule)
            .put("retry_key",retryKey).put("stop_repair",failure !is IllegalArgumentException && failure !is org.json.JSONException)
            .put("requirement",issue.hint.ifBlank { failure.message.orEmpty().take(1200) })
            .put("submitted",if(bounded) draft else JSONObject.NULL).put("draft_in_original_tool_call",true)
            .put("next","本轮先核对错误；可action=form取本操作的小表，或用原只读入口核对来源和当前记录，再仅重交失败部分。已成功的操作不要重做；字段可持续修正，断网、存储故障或仍有冲突则保留草稿停止。不能为过关改写本意或覆盖并发新版本。")
    }
}
