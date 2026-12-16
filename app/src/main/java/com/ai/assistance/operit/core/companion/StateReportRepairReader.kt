package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.tools.InternalStateReadResultData
import com.ai.assistance.operit.data.model.ToolResult
import org.json.JSONObject

/** Read-only requests during repair share the original frame. No action executor,
 * interaction clock or pending-read adoption gate is advanced here. */
internal object StateReportRepairReader {
    const val instructions = "需要核对时只输出<operit_state_lookup>{\"section\":\"contract|source|foundation|inner_family|inner_pending|inner_chunk|inner_record_chunk|episode|episode_category|experience|direction|concerns|concern_config|decision|feedback|union|rest|dream|dream_understanding|action\",\"id\":\"目标ID\",\"offset\":0}</operit_state_lookup>。source必带事件id，材料ID不能当事件查。按ID核对原版本用目标记录的section和id，查契约用contract及主题id。这是同轮只读查阅，不是执行工具或新一轮经历。得到材料后再按原要求返回报告。不能借查阅取得本轮新候选的跨轮采用资格。"
    private val sections=setOf("contract","source","foundation","inner_family","inner_pending","inner_chunk","inner_record_chunk","episode","episode_category","experience","direction","concerns","concern_config","decision","feedback","union","rest","dream","dream_understanding","action")
    fun lookup(output: String): JSONObject? {
        val text=com.ai.assistance.operit.util.ChatUtils.removeThinkingContent(output).trim()
        if(!text.startsWith("<operit_state_lookup>")) return null
        require(text.endsWith("</operit_state_lookup>")) { "只读查阅标记未完整闭合" }
        val row=SubjectContracts.parseObject(text.removePrefix("<operit_state_lookup>").removeSuffix("</operit_state_lookup>"),"lookup")
        SubjectContracts.fields(row,setOf("section","id","offset"))
        val section = SubjectContracts.choice(row,"section",sections)
        SubjectContracts.queryId(section, row.opt("id") as? String)
        require(row.optInt("offset",0)>=0)
        return row
    }
    fun read(context: Context, frame: InternalStateFrame, request: JSONObject): Pair<InternalStateFrame,String> {
        val section=SubjectContracts.choice(request,"section",sections)
        val store=InternalStateStore(context)
        val privateContext=!store.recipientScope(frame.roleId,frame.chatId)
        val body=store.inspectCategory(frame.roleId,frame.chatId,section,request.optString("id").takeIf(String::isNotBlank),request.optInt("offset",0)).toString()
        require(body.length<=SubjectContracts.JSON_CHARS) { "只读结果太长，请使用原分页入口" }
        val result=ToolResult(toolName="companion_internal_state",success=true,
            result=InternalStateReadResultData(body,frame.roleId,frame.chatId,section,privateContext))
        // Native read receipts must bind to a staged host instruction, never an arbitrary
        // system turn. Reuse the same frame without preparing a new interaction.
        val turns=CurrentRequestContext.bindInternalStateFrame(CurrentRequestContext.stage(listOf(
            PromptTurn(PromptTurnKind.TOOL_RESULT,body,toolName="companion_internal_state")),RuntimeContextSections()),frame)
        val bound=SubjectToolMaterials.attach(turns,System.currentTimeMillis(),listOf(result))
        val next=requireNotNull(CurrentRequestContext.internalStateFrame(bound))
        // Reading candidate content supplies facts only; original adoption eligibility stays fixed.
        return next.copy(innerPending=frame.innerPending,innerReadParts=frame.innerReadParts) to bound.last().content
    }
}
