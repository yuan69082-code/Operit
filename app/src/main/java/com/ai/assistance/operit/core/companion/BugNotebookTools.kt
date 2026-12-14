package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.tools.ToolInputs
import android.content.Context
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.util.BugNotebook
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

object BugNotebookTools {
    const val name = "companion_bug"
    internal fun requireCaller(role: String, chat: String,
        runtime: com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.ToolRuntimeContext?) {
        require(runtime != null && runtime.callerCardId.orEmpty() == role && runtime.callerChatId == chat) {
            "Bug本身份必须由当前执行窗口绑定"
        }
    }
    fun prompt() = ToolPrompt(name = name,
        description = "本地Bug本。遇到实际报错或功能失常应主动report，写title和detail，可补expected、steps、event。分清事实与推测，不写密钥，不编造修复结论。只登记技术问题，不安排重试。list分页读取自己在当前窗口的记录，get用id查详情、guidance修正提示及repair_context拒绝稿；本助手私聊也可读取宿主附送的本助手后台故障。拒绝稿仅供修正参考，不能原样重放旧帧或副作用操作。不能读其他窗口/助手或修改解决状态。报告失败不要递归报告自己。",
        parametersStructured = listOf(
            ToolParameterSchema("action", "string", "report/list/get", true),
            ToolParameterSchema("title", "string", "问题标题", false),
            ToolParameterSchema("detail", "string", "实际现象与已有报错，未知原因明确写未知", false),
            ToolParameterSchema("expected", "string", "原本预期的行为", false),
            ToolParameterSchema("steps", "string", "可复现步骤及已经尝试的操作", false),
            ToolParameterSchema("event", "string", "已有事件或回执ID，不编造", false),
            ToolParameterSchema("id", "string", "get的记录ID", false),
            ToolParameterSchema("offset", "string", "list分页起点，默认0，每页20条", false)))

    fun register(handler: AIToolHandler, context: Context) {
        handler.registerTool(name, descriptionGenerator = { "记录或查看本窗口Bug本" }, executor = { tool ->
            fun value(key: String) = tool.parameters.firstOrNull { it.name == key }?.value?.trim().orEmpty()
            try {
                val chat = value("__operit_package_chat_id").also { require(it.isNotBlank()) { "缺少当前窗口身份" } }
                val role = value("__operit_package_caller_card_id")
                requireCaller(role, chat, com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext())
                val book = BugNotebook(context)
                val result = when (value("action")) {
                    "report" -> book.report("model", value("title"), value("detail"), role, chat,
                        event = value("event"), expected = value("expected"), steps = value("steps"),
                        disposition = "模型报告的现象，待用户核验；未自动判定根因或完成修复")
                    "list" -> {
                        val offset = ToolInputs.integer("offset", value("offset").ifBlank { "0" })
                        val rows = book.page(offset, role = role, chat = chat)
                        JSONObject().put("items", JSONArray(rows.map { row -> JSONObject()
                            .put("id", row.getString("id")).put("title", row.getString("title"))
                            .put("status", row.getString("status")).put("count", row.getLong("count"))
                            .put("last_at", row.getLong("last_at")) }))
                            .put("next_offset", if (rows.size == 20) offset + 20 else JSONObject.NULL)
                    }
                    "get" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO +
                        com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                        requireNotNull(book.feedbackDetail(value("id"), role, chat,
                            com.ai.assistance.operit.util.FailureFeedback.roleWideAllowed(context, role, chat))) { "记录不存在或不属于当前窗口" }
                    }
                    else -> error("只支持report/list/get")
                }
                ToolResult(name, true, StringResultData(result.toString()))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (invalid: ToolInputs.Invalid) { ToolInputs.rejected(tool, invalid.message.orEmpty()) }
            catch (failure: Exception) {
                // No recursive tool request or success receipt if recording itself failed.
                ToolResult(name, false, StringResultData(""), "Bug本操作未完成：${failure.message}")
            }
        })
    }
}
