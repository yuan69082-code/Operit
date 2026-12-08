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
        return JSONObject().put("saved",false).put("field",issue.path).put("rule",issue.rule)
            .put("requirement",issue.hint.ifBlank { failure.message.orEmpty().take(1200) })
            .put("submitted",if(bounded) draft else JSONObject.NULL).put("draft_in_original_tool_call",true)
            .put("next","本轮先核对错误；可action=form取本操作的小表，或用原只读入口核对来源和当前记录，再仅重交失败部分。已成功的操作不要重做；同一问题最多修正3次，断网、存储故障或仍有冲突则保留草稿停止。不能为过关改写本意或覆盖并发新版本。")
    }
}
