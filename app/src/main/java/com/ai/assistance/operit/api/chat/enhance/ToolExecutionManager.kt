package com.ai.assistance.operit.api.chat.enhance

import com.ai.assistance.operit.core.companion.SurprisePrivacy
import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.AIToolHookDecision
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolExecutor
import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.core.tools.climode.CliToolModeSupport
import com.ai.assistance.operit.core.tools.climode.ToolExposureMode
import com.ai.assistance.operit.data.model.ToolInvocation
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.util.stream.StreamCollector
import com.ai.assistance.operit.data.preferences.CharacterCardToolAccessResolver
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.ui.common.displays.MessageContentParser
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.stream.plugins.StreamXmlPlugin
import com.ai.assistance.operit.util.stream.splitBy
import com.ai.assistance.operit.util.stream.stream
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import com.ai.assistance.operit.core.companion.SubjectActions
import com.ai.assistance.operit.core.companion.InternalStateFrame

/** Utility class for managing tool executions */
object ToolExecutionManager {
    private const val TAG = "ToolExecutionManager"
    private const val PACKAGE_PROXY_TOOL_NAME = "package_proxy"
    private const val PACKAGE_CALLER_NAME_PARAM = "__operit_package_caller_name"
    private const val PACKAGE_CHAT_ID_PARAM = "__operit_package_chat_id"
    private const val PACKAGE_CALLER_CARD_ID_PARAM = "__operit_package_caller_card_id"
    private val toolRuntimeContextThreadLocal = ThreadLocal<ToolRuntimeContext?>()

    data class ToolRuntimeContext(
        val callerCardId: String? = null,
        val toolExposureMode: ToolExposureMode = ToolExposureMode.FULL,
        val hostInvocationId: String? = null,
        val callerChatId: String? = null,
        val memoryFence: String? = null,
        val subjectFrame: InternalStateFrame? = null
    )

    private data class ResolvedToolTarget(
        val tool: AITool,
        val displayName: String
    )

    /**
     * Tool round markup is injected into the assistant stream right after model text that usually
     * ends mid-line. The XML block detector only opens a block at a line boundary, so markup glued
     * onto the previous character is rendered as plain model text, and is re-parsed out of history
     * as assistant text instead of a tool result. Keep every injected block on its own line.
     */
    internal fun ensureOwnLine(content: String): String {
        val withLeadingBreak = if (content.startsWith("\n")) content else "\n$content"
        return if (withLeadingBreak.endsWith("\n")) withLeadingBreak else "$withLeadingBreak\n"
    }

    private fun resolveToolTarget(tool: AITool): ResolvedToolTarget {
        if (tool.name != PACKAGE_PROXY_TOOL_NAME &&
            tool.name != CliToolModeSupport.PROXY_TOOL_NAME
        ) {
            return ResolvedToolTarget(tool = tool, displayName = tool.name)
        }

        val targetToolName = tool.parameters
            .firstOrNull { it.name == "tool_name" }
            ?.value
            ?.trim()
            .orEmpty()
        if (targetToolName.isBlank()) {
            return ResolvedToolTarget(tool = tool, displayName = tool.name)
        }

        val forwardedParameters = resolveProxyParameters(tool)
        return ResolvedToolTarget(
            tool = AITool(name = targetToolName, parameters = forwardedParameters),
            displayName = targetToolName
        )
    }

    private fun resolveDisplayToolName(tool: AITool): String {
        return resolveToolTarget(tool).displayName
    }

    private fun isJsPackageTool(toolName: String, jsPackageNames: Set<String>): Boolean {
        val toolNameParts = toolName.split(':', limit = 2)
        val packageName = toolNameParts.getOrNull(0)
        return toolNameParts.size == 2 &&
            packageName != null &&
            jsPackageNames.contains(packageName)
    }

    internal fun currentToolRuntimeContext(): ToolRuntimeContext? =
        toolRuntimeContextThreadLocal.get()

    internal fun inheritedRuntimeContext(): kotlin.coroutines.CoroutineContext =
        toolRuntimeContextThreadLocal.asContextElement(currentToolRuntimeContext()) +
            com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(
                com.ai.assistance.operit.data.preferences.AssistantScope.callerId())

    private fun addPackageContextParamIfMissing(
        params: MutableList<ToolParameter>,
        name: String,
        value: String?
    ) {
        if (value.isNullOrBlank()) {
            return
        }
        if (params.any { it.name == name }) {
            return
        }
        params.add(ToolParameter(name, value))
    }

    internal fun injectPackageCallContext(
        invocation: ToolInvocation,
        jsPackageNames: Set<String>,
        callerName: String?,
        callerChatId: String?,
        callerCardId: String?
    ): ToolInvocation {
        val resolvedTargetTool = resolveToolTarget(invocation.tool).tool
        if (resolvedTargetTool.name in setOf("request_voice_call", "cancel_voice_call", "stickers", "group_chat", "group_game", "assistant_relationship") ||
            resolvedTargetTool.name in com.ai.assistance.operit.core.companion.CompanionTools.names) {
            // Bind the request to the executing conversation, never an AI-supplied chat ID.
            val parameters = resolvedTargetTool.parameters.filterNot {
                it.name in setOf(PACKAGE_CHAT_ID_PARAM, PACKAGE_CALLER_CARD_ID_PARAM, PACKAGE_CALLER_NAME_PARAM)
            }.toMutableList()
            addPackageContextParamIfMissing(parameters, PACKAGE_CHAT_ID_PARAM, callerChatId)
            addPackageContextParamIfMissing(parameters, PACKAGE_CALLER_CARD_ID_PARAM, callerCardId)
            addPackageContextParamIfMissing(parameters, PACKAGE_CALLER_NAME_PARAM, callerName)
            return invocation.copy(tool = resolvedTargetTool.copy(parameters = parameters))
        }
        if (!isJsPackageTool(resolvedTargetTool.name, jsPackageNames)) {
            return invocation
        }

        val updatedParams = invocation.tool.parameters.toMutableList()
        addPackageContextParamIfMissing(updatedParams, PACKAGE_CALLER_NAME_PARAM, callerName)
        addPackageContextParamIfMissing(updatedParams, PACKAGE_CHAT_ID_PARAM, callerChatId)
        addPackageContextParamIfMissing(updatedParams, PACKAGE_CALLER_CARD_ID_PARAM, callerCardId)

        if (updatedParams.size == invocation.tool.parameters.size) {
            return invocation
        }

        return invocation.copy(
            tool = invocation.tool.copy(parameters = updatedParams)
        )
    }

    private fun getParameterValue(tool: AITool, name: String): String? {
        return tool.parameters.firstOrNull { it.name == name }?.value?.trim()
    }

    private fun isInvocationAllowedForRoleCard(
        invocation: ToolInvocation,
        roleCardToolAccess: com.ai.assistance.operit.data.preferences.ResolvedCharacterCardToolAccess
    ): Boolean {
        val toolName = invocation.tool.name.trim()
        val resolvedTarget = resolveToolTarget(invocation.tool).tool

        return when {
            toolName == CliToolModeSupport.SEARCH_TOOL_NAME -> true

            toolName == CliToolModeSupport.PROXY_TOOL_NAME -> {
                isResolvedTargetAllowedForRoleCard(resolvedTarget, roleCardToolAccess)
            }

            toolName == "use_package" -> {
                if (!roleCardToolAccess.isBuiltinToolAllowed("use_package")) {
                    false
                } else {
                    val sourceName = getParameterValue(invocation.tool, "package_name").orEmpty()
                    sourceName.isBlank() || roleCardToolAccess.isExternalSourceAllowed(sourceName)
                }
            }

            toolName == PACKAGE_PROXY_TOOL_NAME -> {
                if (!roleCardToolAccess.isBuiltinToolAllowed("package_proxy")) {
                    false
                } else {
                    val resolvedTargetName = resolvedTarget.name.trim()
                    if (resolvedTargetName == com.ai.assistance.operit.core.companion.SurpriseTool.NAME) {
                        roleCardToolAccess.isBuiltinToolAllowed(resolvedTargetName)
                    } else if (resolvedTargetName.isBlank() || !resolvedTargetName.contains(':')) {
                        true
                    } else {
                        isResolvedTargetAllowedForRoleCard(resolvedTarget, roleCardToolAccess)
                    }
                }
            }

            toolName.contains(':') -> {
                val sourceName = toolName.substringBefore(':').trim()
                sourceName.isBlank() || roleCardToolAccess.isExternalSourceAllowed(sourceName)
            }

            else -> roleCardToolAccess.isBuiltinToolAllowed(toolName)
        }
    }

    // The wake gate runs before dispatch. An empty submission receipt would be treated as an
    // uncertain write and stop the model before it can give its final message or quiet decision.
    internal fun wakeDenialResult(toolName: String, reason: String): ToolResult {
        val detail = if (toolName in com.ai.assistance.operit.core.companion.SubjectSubmissionForms.tools)
            JSONObject().put("status", "denied").put("executed", false).put("saved", false).toString()
        else ""
        return ToolResult(toolName, false, StringResultData(detail), reason, executionStatus = "denied")
    }

    private fun buildRoleCardDeniedResult(
        context: Context,
        invocation: ToolInvocation
    ): ToolResult {
        return ToolResult(
            toolName = resolveDisplayToolName(invocation.tool),
            success = false,
            result = StringResultData(""),
            error = context.getString(R.string.character_card_tool_access_denied_runtime)
        )
    }

    private fun isEnglishLanguage(context: Context): Boolean {
        return !LocaleUtils.usesChineseContent(context)
    }

    private fun buildToolExposureDeniedResult(
        context: Context,
        invocation: ToolInvocation,
        toolExposureMode: ToolExposureMode
    ): ToolResult? {
        val toolName = invocation.tool.name.trim()
        val useEnglish = isEnglishLanguage(context)
        val errorMessage =
            when {
                toolExposureMode == ToolExposureMode.CLI &&
                    !CliToolModeSupport.isCliPublicTool(toolName) -> {
                    CliToolModeSupport.buildCliTopLevelRestrictionErrorMessage(
                        attemptedToolName = resolveDisplayToolName(invocation.tool),
                        useEnglish = useEnglish
                    )
                }

                toolExposureMode == ToolExposureMode.FULL &&
                    CliToolModeSupport.isCliPublicTool(toolName) -> {
                    CliToolModeSupport.buildCliModeUnavailableMessage(useEnglish)
                }

                else -> null
            } ?: return null

        val resultToolName =
            if (toolExposureMode == ToolExposureMode.CLI &&
                !CliToolModeSupport.isCliPublicTool(toolName)
            ) {
                resolveDisplayToolName(invocation.tool)
            } else {
                toolName
            }

        return ToolResult(
            toolName = resultToolName,
            success = false,
            result = StringResultData(""),
            error = errorMessage
        )
    }

    private fun isResolvedTargetAllowedForRoleCard(
        resolvedTarget: AITool,
        roleCardToolAccess: com.ai.assistance.operit.data.preferences.ResolvedCharacterCardToolAccess
    ): Boolean {
        val resolvedTargetName = resolvedTarget.name.trim()
        if (resolvedTargetName.isBlank()) {
            return true
        }

        val usePackageSourceName =
            if (resolvedTargetName == "use_package") {
                getParameterValue(resolvedTarget, "package_name")
            } else {
                null
            }

        return CliToolModeSupport.isToolNameAllowedForRoleCard(
            toolName = resolvedTargetName,
            usePackageSourceName = usePackageSourceName,
            roleCardToolAccess = roleCardToolAccess
        )
    }

    private fun resolveProxyParameters(tool: AITool): List<ToolParameter> {
        val paramsRaw = tool.parameters
            .firstOrNull { it.name == "params" }
            ?.value
            ?.trim()
            .orEmpty()
        if (paramsRaw.isBlank()) {
            return emptyList()
        }

        val paramsObject = runCatching { JSONObject(paramsRaw) }.getOrNull() ?: return emptyList()
        val forwardedParameters = mutableListOf<ToolParameter>()
        val keys = paramsObject.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = paramsObject.opt(key)
            val valueString = when (value) {
                null, JSONObject.NULL -> "null"
                is String -> value
                else -> value.toString()
            }
            forwardedParameters.add(ToolParameter(name = key, value = valueString))
        }
        return forwardedParameters
    }

    /**
     * 从 AI 响应中提取工具调用。
     * @param response AI 的响应字符串。
     * @return 检测到的工具调用列表。
     */
    suspend fun extractToolInvocations(response: String): List<ToolInvocation> {
        val invocations = mutableListOf<ToolInvocation>()
        val content = response

        val charStream = content.stream()
        val plugins = listOf(StreamXmlPlugin())

        charStream.splitBy(plugins).collect { group ->
            val chunkContent = StringBuilder()
            group.stream.collect { chunk -> chunkContent.append(chunk) }
            val chunkString = chunkContent.toString()

            if (chunkString.isEmpty()) return@collect

            if (group.tag is StreamXmlPlugin) {
                ChatMarkupRegex.toolCallPattern.findAll(chunkString).forEach { toolMatch ->
                    val toolName = toolMatch.groupValues.getOrNull(2) ?: return@forEach
                    val toolBody = toolMatch.groupValues.getOrNull(3).orEmpty()

                    val parameters = mutableListOf<ToolParameter>()
                    MessageContentParser.toolParamPattern.findAll(toolBody)
                        .forEach { paramMatch ->
                            val paramName = paramMatch.groupValues[1]
                            val paramValue = paramMatch.groupValues[2]
                            parameters.add(ToolParameter(paramName, unescapeXml(paramValue)))
                        }

                    val tool = AITool(name = toolName, parameters = parameters)
                    invocations.add(
                        ToolInvocation(
                            tool = tool,
                            rawText = toolMatch.value,
                            responseLocation = toolMatch.range
                        )
                    )
                }
            }
        }

        AppLogger.d(
            TAG,
            "Found ${invocations.size} tool invocations: ${invocations.map { resolveDisplayToolName(it.tool) }}"
        )
        return invocations
    }

    /**
     * Unescapes XML special characters
     * @param input The XML escaped string
     * @return Unescaped string
     */
    private fun unescapeXml(input: String): String {
        var result = input

        // 处理 CDATA 标记
        if (result.startsWith("<![CDATA[") && result.endsWith("]]>")) {
            result = result.substring(9, result.length - 3)
        }

        // 即使没有完整的 CDATA 标记，也尝试清理末尾的 ]]> 和开头的 <![CDATA[
        if (result.endsWith("]]>")) {
            result = result.substring(0, result.length - 3)
        }

        if (result.startsWith("<![CDATA[")) {
            result = result.substring(9)
        }

        return result.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
    }

    /**
     * Execute a tool safely, with parameter validation
     *
     * @param invocation The tool invocation to execute
     * @param executor The tool executor to use
     * @return The result of the tool execution
     */
    fun executeToolSafely(
        invocation: ToolInvocation,
        executor: ToolExecutor,
        toolHandler: AIToolHandler? = null
    ): Flow<ToolResult> {
        val tool = ToolInputs.normalize(invocation.tool)
        ToolInputs.rejection(tool, executor)?.let { rejected -> return flow { emit(rejected) } }

        return executor.invokeAndStream(tool).catch { e ->
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLogger.e(TAG, "Tool execution error: ${invocation.tool.name}", e)
            toolHandler?.notifyToolExecutionError(invocation.tool, e)
            emit(
                ToolResult(
                    toolName = invocation.tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = "Tool execution error: ${e.message}",
                    executionStatus = "unknown"
                )
            )
        }
    }

    /**
     * Check if a tool requires permission and verify if it has permission
     *
     * @param androidContext Android context used to resolve permission error messages
     * @param toolHandler The AIToolHandler instance to use for permission checks
     * @param invocation The tool invocation to check permissions for
     * @return A pair containing (has permission, error result if no permission)
     */
    suspend fun checkToolPermission(
        androidContext: Context,
        toolHandler: AIToolHandler,
        invocation: ToolInvocation,
        toolExposureMode: ToolExposureMode = ToolExposureMode.FULL
    ): Pair<Boolean, ToolResult?> {
        val resolvedTarget = resolveToolTarget(invocation.tool)
        val permissionTool =
            if (toolExposureMode == ToolExposureMode.CLI &&
                invocation.tool.name == CliToolModeSupport.PROXY_TOOL_NAME
            ) {
                invocation.tool
            } else {
                resolvedTarget.tool
            }

        if (toolExposureMode == ToolExposureMode.CLI &&
            (invocation.tool.name == CliToolModeSupport.SEARCH_TOOL_NAME ||
                invocation.tool.name == CliToolModeSupport.PROXY_TOOL_NAME)
        ) {
            toolHandler.notifyToolPermissionChecked(
                permissionTool,
                granted = true,
                reason = "CLI public tool"
            )
            return Pair(true, null)
        }

        // 检查是否强制拒绝权限（deny_tool标记）
        val hasPromptForPermission = !invocation.rawText.contains("deny_tool")

        if (hasPromptForPermission) {
            // 检查权限，如果需要则弹出权限请求界面
            val toolPermissionSystem = toolHandler.getToolPermissionSystem()
            val permissionResult = toolPermissionSystem.checkToolPermission(permissionTool)

            if (!permissionResult.isGranted) {
                val errorMessage =
                    androidContext.getString(requireNotNull(permissionResult.errorMessageResId))
                val errorResult =
                    ToolResult(
                        toolName = resolvedTarget.displayName,
                        success = false,
                        result = StringResultData(""),
                        error = errorMessage
                    )
                toolHandler.notifyToolPermissionChecked(
                    permissionTool,
                    granted = false,
                    reason = errorMessage
                )
                return Pair(false, errorResult)
            }

            toolHandler.notifyToolPermissionChecked(permissionTool, granted = true)
            return Pair(true, null)
        }

        toolHandler.notifyToolPermissionChecked(
            permissionTool,
            granted = true,
            reason = "Permission check bypassed by deny_tool tag."
        )
        return Pair(true, null)
    }

    /**
     *
     * 执行工具调用，包括权限检查、并行/串行执行和结果聚合。
     * @param invocations 要执行的工具调用列表。
     * @param toolHandler AIToolHandler 的实例。
     * @param packageManager PackageManager 的实例。
     * @param collector 按原始调用顺序输出最终结果的 StreamCollector。
     * @return 有序结果及已经输出的 XML，供循环内模型历史复用。
     */
    suspend fun executeInvocations(
        invocations: List<ToolInvocation>,
        context: Context,
        toolHandler: AIToolHandler,
        packageManager: PackageManager,
        collector: StreamCollector<String>,
        toolExposureMode: ToolExposureMode = ToolExposureMode.FULL,
        callerName: String? = null,
        callerChatId: String? = null,
        callerCardId: String? = null,
        subjectFrame: InternalStateFrame? = null,
        activityId: String? = null,
        subjectRound: Int = 0,
        memoryFence: String? = null
    ): ToolExecutionBatch = coroutineScope {
        val trace = com.ai.assistance.operit.core.experience.RequestDiagnostics(context)
        val traceKey = trace.active(callerChatId, callerCardId)
        trace.append(traceKey, "模型选择的工具", invocations.joinToString("\n") { it.tool.name })
        val orderedResults = OrderedToolResults(invocations.size) { markup ->
            collector.emit(ensureOwnLine(markup))
        }
        val actions = subjectFrame?.let {
            require(it.roleId == callerCardId && it.chatId == callerChatId)
            SubjectActions(context, it)
        }
        val actionIds = mutableMapOf<Int, String>()
        val activity = com.ai.assistance.operit.core.companion.ActivityNotes.current(callerChatId)
            ?.takeIf { it.id == activityId && it.role == callerCardId }
        fun visibleResult(index: Int, result: ToolResult): ToolResult =
            if (SurprisePrivacy.privateRequest(resolveToolTarget(invocations[index].tool).tool)) SurprisePrivacy.masked(result)
            else SurprisePrivacy.retained(result)
        suspend fun activityReceipt(index: Int, result: ToolResult?) {
            activity?.let { ref -> com.ai.assistance.operit.core.companion.ActivityNotes.operation(context, ref,
                actionIds[index] ?: invocations[index].hostInvocationId,
                resolveDisplayToolName(invocations[index].tool), result?.let { visibleResult(index, it) }, invocations[index].tool) }
        }
        val eligible = mutableListOf<IndexedValue<ToolInvocation>>()
        for ((index, invocation) in invocations.withIndex()) {
          try {
            require(invocation.tool.parameters.count { it.name == SubjectActions.DECLARATION } <= 1)
            val declaration = invocation.tool.parameters.firstOrNull { it.name == SubjectActions.DECLARATION }?.value
            val clean = invocation.copy(tool = invocation.tool.copy(parameters =
                invocation.tool.parameters.filterNot { it.name == SubjectActions.DECLARATION }))
            if (actions == null) {
                require(declaration == null) { "内部操作关联只在指定主体请求中使用" }
                eligible.add(IndexedValue(index, clean))
            } else {
                // Stable position in this persisted request frame; contents are separately bound.
                val id = com.ai.assistance.operit.core.companion.InnerStructure.hash("${actions.frame.id}:$subjectRound:$index")
                val target = resolveToolTarget(clean.tool).tool
                // A qualified target can be registered lazily after permission checks.
                // Inspect the existing registration without activating a package here.
                val protectUncertainQuery = activity != null && ':' in target.name &&
                    toolHandler.getToolExecutor(target.name).let {
                        it == null || it is com.ai.assistance.operit.core.tools.mcp.MCPToolExecutor
                    }
                val claim = actions.claim(id, target, declaration, activity?.id, protectUncertainQuery)
                actionIds[index] = claim.id
                if (claim.execute) eligible.add(IndexedValue(index, clean.copy(hostInvocationId = id)))
                else orderedResults.complete(index, requireNotNull(claim.replay))
            }
          } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
          catch (failure: Exception) {
            // Invalid metadata or a failed pre-execution write must not rerun the business turn.
            AppLogger.e(TAG, "操作登记或来源校验失败，当前操作未执行", failure)
            com.ai.assistance.operit.util.BugNotebook.capture(context, "tool_registration", "操作登记失败：${resolveDisplayToolName(invocation.tool)}", failure,
                role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(), event = invocation.hostInvocationId,
                disposition = "当前操作未执行，其他操作的成功回执保留",
                guidance = "按原错误检查参数、操作关联和真实来源，读取当前记录后修正；不要重放本批已成功的工具。")
            orderedResults.complete(index, SubjectActions.registrationRejection(resolveDisplayToolName(invocation.tool), failure))
          }
        }
        suspend fun complete(index: Int, result: ToolResult, denied: Boolean = false): ToolResult {
            if (!result.success && !denied && result.executionStatus !in setOf("denied", "cancelled", "interrupted") &&
                resolveToolTarget(invocations[index].tool).tool.name != "companion_bug") {
                com.ai.assistance.operit.util.BugNotebook.capture(context, "tool", "工具失败：${resolveDisplayToolName(invocations[index].tool)}",
                    detail = result.error ?: "工具返回失败，未提供原因", role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(),
                    event = actionIds[index] ?: invocations[index].hostInvocationId,
                    disposition = if (result.mayCorrectInput) "本轮可修正失败的参数。保留已成功部分，不重放。"
                        else "执行状态：${result.executionStatus ?: "failed"}。失败回执已返回；可能有部分步骤成功，先查实际结果。",
                    guidance = "查看原错误及该工具的参数说明，修正失败部分。若结果未知或有外部副作用，先读取记录核实再决定补做，禁止重放成功部分；权限或服务问题需如实说明。",
                    repairContext = org.json.JSONObject().put("tool", resolveDisplayToolName(invocations[index].tool))
                        .put("parameter_names", org.json.JSONArray(invocations[index].tool.parameters
                            .filterNot { it.name.startsWith("__operit_") }.map { it.name }))
                        .put("execution_status", result.executionStatus ?: "failed").toString())
            }
            val saved = if (actions == null) result else try {
                withContext(kotlinx.coroutines.NonCancellable) {
                    actions.finish(requireNotNull(actionIds[index]), result,
                        if (denied) "denied" else result.executionStatus ?: if (result.success) "completed" else "failed")
                }
            } catch (failure: Exception) {
                // Execution already happened. Keep the pending durable request and expose uncertainty;
                // never throw a storage failure into the generation retry loop.
                AppLogger.e(TAG, "操作回执保存失败；禁止自动重跑", failure)
                com.ai.assistance.operit.util.BugNotebook.capture(context, "tool_receipt", "操作执行后回执未保存", failure,
                    role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(), event = actionIds[index].orEmpty(),
                    disposition = "工具已经执行，回执保存失败；执行结果须核实，不能据此判定没有执行",
                    guidance = "先查询目标应用或已有操作记录，核实是否已成功；禁止直接重放。存储问题需保留原错误，不假称补写成功。")
                result.copy(success = false, error = "回执未可靠保存，执行结果未知；不得自动重试。",
                    subjectActionId = actionIds[index], executionStatus = "unknown")
            }
            try { withContext(kotlinx.coroutines.NonCancellable) { activityReceipt(index, saved) } }
            catch (failure: Exception) { AppLogger.e(TAG, "活动回执展示索引未保存；实际操作记录保留，禁止重跑", failure) }
            orderedResults.complete(index, saved, visibleResult(index, saved))
            return saved
        }
        suspend fun runRecorded(index: Int, invocation: ToolInvocation, runtime: ToolRuntimeContext): ToolResult {
            try {
                actions?.started(requireNotNull(actionIds[index]))
                activityReceipt(index, null)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // A start-record failure must not escape into a whole-turn retry after
                // other tools in this batch may already have produced side effects.
                AppLogger.e(TAG, "开始执行记录未保存，当前操作未执行", failure)
                com.ai.assistance.operit.util.BugNotebook.capture(context, "tool_registration", "开始执行记录未保存", failure,
                    role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(), event = invocation.hostInvocationId,
                    disposition = "当前工具未执行；其他工具的成功结果保留")
                return ToolResult(resolveDisplayToolName(invocation.tool), false, StringResultData(""),
                    "开始执行记录未保存，当前操作未执行。", executionStatus = "denied")
            }
            return try { executeTool(context, invocation, toolHandler, packageManager, runtime) }
            catch (failure: Exception) {
                com.ai.assistance.operit.util.BugNotebook.capture(context, "tool", "工具执行异常：${resolveDisplayToolName(invocation.tool)}", failure,
                    role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(), event = invocation.hostInvocationId)
                val unknown = ToolResult(resolveDisplayToolName(invocation.tool), false, StringResultData(""),
                    "执行中断，结果未知：${failure.javaClass.simpleName}", executionStatus = "unknown")
                if (actions != null) withContext(kotlinx.coroutines.NonCancellable) {
                    try { actions.finish(requireNotNull(actionIds[index]), unknown, "unknown") }
                    catch (save: Exception) { AppLogger.e(TAG, "中断回执保存失败，保留待确认请求", save) }
                }
                withContext(kotlinx.coroutines.NonCancellable) {
                    try { activityReceipt(index, unknown) }
                    catch (save: Exception) { AppLogger.e(TAG, "活动中断回执未保存；不得视为成功", save) }
                }
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                unknown
            }
        }
        // 默认工具注册现在可能在启动阶段被延后；这里确保在真正执行工具前已完成注册
        // registerDefaultTools() 是幂等且线程安全的，可安全重复调用
        withContext(Dispatchers.Default) {
            toolHandler.registerDefaultTools()
        }

        val roleCardToolAccess = if (callerCardId.isNullOrBlank()) {
            null
        } else {
            runCatching {
                CharacterCardToolAccessResolver
                    .getInstance(context)
                    .resolve(callerCardId, packageManager, includeExternalSources = eligible.any { (_, invocation) ->
                        val target = resolveToolTarget(invocation.tool).tool.name
                        ':' in target || target == "use_package" || invocation.tool.name == PACKAGE_PROXY_TOOL_NAME
                    })
            }.onFailure { error ->
                AppLogger.e(TAG, "角色卡工具权限解析失败: callerCardId=$callerCardId", error)
            }.getOrNull()
        }
        val toolRuntimeContext =
            ToolRuntimeContext(
                callerCardId = callerCardId,
                callerChatId = callerChatId,
                memoryFence = memoryFence,
                subjectFrame = subjectFrame,
                toolExposureMode = toolExposureMode
            )

        // 1. 顶层工具暴露模式拦截
        val toolExposurePermittedInvocations = mutableListOf<IndexedValue<ToolInvocation>>()
        for ((index, invocation) in eligible) {
            val deniedResult = buildToolExposureDeniedResult(context, invocation, toolExposureMode)
            if (deniedResult == null) {
                toolExposurePermittedInvocations.add(IndexedValue(index, invocation))
            } else {
                toolHandler.notifyToolExecutionResult(invocation.tool, deniedResult)
                complete(index, deniedResult, true)
            }
        }

        // 2. 角色卡工具权限拦截（优先于权限弹窗与包自动激活）
        val roleCardPermittedInvocations = mutableListOf<IndexedValue<ToolInvocation>>()
        for ((index, invocation) in toolExposurePermittedInvocations) {
            val deniedResult = if (roleCardToolAccess?.customEnabled == true &&
                !isInvocationAllowedForRoleCard(invocation, roleCardToolAccess)
            ) {
                buildRoleCardDeniedResult(context, invocation)
            } else {
                null
            }

            if (deniedResult == null) {
                roleCardPermittedInvocations.add(IndexedValue(index, invocation))
            } else {
                toolHandler.notifyToolExecutionResult(invocation.tool, deniedResult)
                complete(index, deniedResult, true)
            }
        }

        // 3. Hook 拦截与权限检查
        val permittedInvocations = mutableListOf<IndexedValue<ToolInvocation>>()
        val wakeRuntime = com.ai.assistance.operit.core.companion.CompanionRuntime
        val roam = wakeRuntime.wanderSlot(context, callerChatId)
        var quotaReached = false
        for ((index, invocation) in roleCardPermittedInvocations) {
          try {
            val target = resolveToolTarget(invocation.tool).tool
            val wakeDenial = com.ai.assistance.operit.core.companion.CompanionRuntime.beforeTool(
                context, callerChatId, target.name, target.parameters.firstOrNull { it.name == "action" }?.value?.trim(),
                target.parameters.firstOrNull { it.name == "section" }?.value?.trim(),
                target = target
            )
            if (wakeDenial != null) {
                val deniedResult = wakeDenialResult(resolveDisplayToolName(invocation.tool), wakeDenial)
                toolHandler.notifyToolExecutionResult(invocation.tool, deniedResult)
                toolHandler.notifyToolExecutionFinished(invocation.tool)
                complete(index, deniedResult, true)
                continue
            }
            toolHandler.notifyToolCallRequested(invocation.tool)
            val interceptionTool = target
            when (val interception = toolHandler.checkToolInterception(interceptionTool)) {
                AIToolHookDecision.Allow -> {
                    val (hasPermission, errorResult) =
                        checkToolPermission(context, toolHandler, invocation, toolExposureMode)
                    if (hasPermission) {
                        if (roam != null && !wakeRuntime.reserveWanderTool(context, roam.first, roam.second)) {
                            quotaReached = true
                            val denied = ToolResult(toolName = resolveDisplayToolName(invocation.tool), success = false,
                                result = StringResultData(""), error = "本次漫游的工具次数已用完", executionStatus = "denied")
                            toolHandler.notifyToolExecutionResult(invocation.tool, denied)
                            toolHandler.notifyToolExecutionFinished(invocation.tool)
                            complete(index, denied, true)
                        } else permittedInvocations.add(IndexedValue(index, invocation))
                    } else {
                        complete(index, checkNotNull(errorResult), true)
                    }
                }

                is AIToolHookDecision.Block -> {
                    val interceptedResult =
                        toolHandler.buildToolInterceptionResult(
                            resolveDisplayToolName(invocation.tool),
                            interception
                        )
                    toolHandler.notifyToolExecutionResult(invocation.tool, interceptedResult)
                    toolHandler.notifyToolExecutionFinished(invocation.tool)
                    complete(index, interceptedResult, true)
                }
            }
          } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
          catch (failure: Exception) {
              com.ai.assistance.operit.util.BugNotebook.capture(context, "tool", "工具准备失败：${resolveDisplayToolName(invocation.tool)}", failure,
                  role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(), event = invocation.hostInvocationId)
              complete(index, ToolResult(resolveDisplayToolName(invocation.tool), false, StringResultData(""),
                  "当前工具未执行：${failure.message}", executionStatus = "denied"), true)
          }
        }

        val injectedInvocations =
            if (callerName.isNullOrBlank() && callerChatId.isNullOrBlank() && callerCardId.isNullOrBlank()) {
                permittedInvocations
            } else {
                // Only qualified package calls need the catalog. Built-ins (and batches
                // fully satisfied from durable receipts) must not wait for unrelated
                // ToolPkg/WebView initialization merely to bind their caller identity.
                val jsPackageNames = if (permittedInvocations.any { ':' in resolveToolTarget(it.value.tool).tool.name })
                    packageManager.getAvailablePackages().keys else emptySet()
                permittedInvocations.map { (index, invocation) ->
                    IndexedValue(
                        index,
                        injectPackageCallContext(
                            invocation = invocation,
                            jsPackageNames = jsPackageNames,
                            callerName = callerName,
                            callerChatId = callerChatId,
                            callerCardId = callerCardId
                        )
                    )
                }
            }

        // 4. 按并行/串行对工具进行分组
        val parallelizableToolNames = setOf(
            "list_files", "read_file", "read_file_part", "read_file_full", "file_exists",
            "find_files", "file_info", "grep_code", "calculate", "ffmpeg_info",
            "visit_web", "download_file"
        )
        val (parallelInvocations, serialInvocations) = injectedInvocations.partition {
            parallelizableToolNames.contains(
                it.value.tool.name
            )
        }

        suspend fun observeResult(invocation: ToolInvocation, result: ToolResult) {
            suspend fun observe(stage: String, block: suspend () -> Unit) {
                com.ai.assistance.operit.util.EventFailureBoundary.run({ failure ->
                    com.ai.assistance.operit.util.BugNotebook.capture(context, "tool_observer", stage, failure,
                        role = callerCardId.orEmpty(), chat = callerChatId.orEmpty(), event = invocation.hostInvocationId,
                        disposition = "实际工具结果保留；观察记录失败不重放工具，继续其他独立工具")
                }, block)
            }
            observe("唤醒工具日志未保存") {
                com.ai.assistance.operit.core.companion.CompanionRuntime.afterTool(context, callerChatId,
                    resolveDisplayToolName(invocation.tool), result.success, result.error.orEmpty(),
                    correctableInput = result.mayCorrectInput)
            }
            observe("工具结果状态索引未保存") {
                com.ai.assistance.operit.core.companion.InternalStateStore.noteTool(context, callerCardId, callerChatId, resolveToolTarget(invocation.tool).tool, result.success, invocation.hostInvocationId)
            }
            observe("工具诊断索引未保存") { trace.tool(traceKey, result) }
        }

        // 5. 执行工具并收集聚合结果
        // 启动并行工具
        val parallelJobs = parallelInvocations.map { (index, invocation) ->
            async {
                val result =
                    runRecorded(index, invocation, toolRuntimeContext.copy(hostInvocationId = invocation.hostInvocationId))
                // Persist before observational hooks: cancellation there must not lose an executed fact.
                observeResult(invocation, complete(index, result))
            }
        }

        // 顺序执行串行工具
        for ((index, invocation) in serialInvocations) {
            val result =
                runRecorded(index, invocation, toolRuntimeContext.copy(hostInvocationId = invocation.hostInvocationId))
            observeResult(invocation, complete(index, result))
        }

        // 等待所有并行任务完成
        parallelJobs.awaitAll()
        // Finish the already admitted part of the batch before stopping the wake.
        if (quotaReached && callerChatId != null) wakeRuntime.stopWander(context, callerChatId, "本次漫游的工具次数已用完")

        val batch = orderedResults.finish()
        trace.append(traceKey, "工具结果已返回对话循环", "已按原始调用顺序组装返回；是否继续请求模型，以后续请求事件为准。")
        return@coroutineScope batch
    }

    /**
     * 聚合单个调用的最终结果。发布由原始调用位置统一控制，避免保存分段结果而模型收到聚合结果。
     */
    private suspend fun executeTool(
        context: Context,
        invocation: ToolInvocation,
        toolHandler: AIToolHandler,
        packageManager: PackageManager,
        runtimeContext: ToolRuntimeContext
    ): ToolResult {
        val toolName = invocation.tool.name
        val displayToolName = resolveDisplayToolName(invocation.tool)

        return withContext(toolRuntimeContextThreadLocal.asContextElement(runtimeContext) +
            com.ai.assistance.operit.data.preferences.AssistantScope.executionContext(runtimeContext.callerCardId)) {
            com.ai.assistance.operit.core.awareness.PhoneAwarenessRuntime.toolStarted()
            try {
                val executor = toolHandler.getToolExecutorOrActivate(toolName)
                if (executor == null) {
                    // 如果仍然为 null，则构建错误消息
                    val errorMessage =
                        buildToolNotAvailableErrorMessage(toolName, packageManager, toolHandler)
                    val notAvailableResult =
                        ToolResult(
                            toolName = displayToolName,
                            success = false,
                            result = StringResultData(""),
                            error = errorMessage
                        )
                    toolHandler.notifyToolExecutionResult(invocation.tool, notAvailableResult)
                    return@withContext notAvailableResult
                }

                // Permissions and package activation can outlive the original calendar slot.
                // Cancellation and the deadline are checked at the actual side-effect boundary.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val target = resolveToolTarget(invocation.tool).tool
                val lateDenial = com.ai.assistance.operit.core.companion.CompanionRuntime.toolTimeDenial(
                    context, runtimeContext.callerChatId, target.name,
                    action = target.parameters.firstOrNull { it.name == "action" }?.value?.trim(),
                    section = target.parameters.firstOrNull { it.name == "section" }?.value?.trim())
                if (lateDenial != null) return@withContext ToolResult(displayToolName, false, StringResultData(""),
                    lateDenial, executionStatus = "denied")
                toolHandler.notifyToolExecutionStarted(invocation.tool)

                val finalResult = aggregateToolResults(
                    displayToolName,
                    executeToolSafely(invocation, executor, toolHandler)
                )
                toolHandler.notifyToolExecutionResult(invocation.tool, finalResult)
                return@withContext finalResult
            } finally {
                com.ai.assistance.operit.core.awareness.PhoneAwarenessRuntime.toolFinished()
                toolHandler.notifyToolExecutionFinished(invocation.tool)
            }
        }
    }

    /** Keep the existing aggregation semantics, but publish this result to both history paths. */
    internal suspend fun aggregateToolResults(
        displayToolName: String,
        source: Flow<ToolResult>
    ): ToolResult {
        val collectedResults = mutableListOf<ToolResult>()
        source.collect { collectedResults.add(it) }
        if (collectedResults.isEmpty()) {
            return ToolResult(
                toolName = displayToolName,
                success = false,
                result = StringResultData(""),
                error = "The tool execution returned no results.",
                executionStatus = "unknown"
            )
        }
        val lastResult = collectedResults.last()
        if (collectedResults.size == 1) return lastResult
        val combinedResultString = collectedResults.joinToString("\n") { res ->
            (if (res.success) res.result.toString() else "Step error: ${res.error ?: "Unknown error"}").trim()
        }.trim()
        return ToolResult(
            toolName = displayToolName,
            success = lastResult.success,
            result = StringResultData(combinedResultString),
            error = lastResult.error,
            executionStatus = if (collectedResults.any { it.executionStatus == "unknown" }) "unknown"
                else if (collectedResults.any { it.success } && collectedResults.any { !it.success }) "partial"
                else if (lastResult.success) "completed" else "failed"
        )
    }

    /**
     * 构建工具不可用的错误信息，统一逻辑避免重复
     */
    private suspend fun buildToolNotAvailableErrorMessage(
        toolName: String,
        packageManager: PackageManager,
        toolHandler: AIToolHandler
    ): String {
        return when {
            toolName.contains('.') && !toolName.contains(':') -> {
                val parts = toolName.split('.', limit = 2)
                "Tool invocation syntax error: for tools inside a package, use the 'packName:toolName' format instead of '${toolName}'. You may want to call '${parts.getOrNull(0)}:${parts.getOrNull(1)}'."
            }

            toolName.contains(':') -> {
                val parts = toolName.split(':', limit = 2)
                val packName = parts[0]
                val toolNamePart = parts.getOrNull(1) ?: ""
                val isJsPackageAvailable = packageManager.getAvailablePackages().containsKey(packName)
                val isMcpServerAvailable = packageManager.getAvailableServerPackages().containsKey(packName)
                val isAvailable = isJsPackageAvailable || isMcpServerAvailable

                if (!isAvailable) {
                    "The tool package or MCP server '$packName' does not exist."
                } else {
                    // 包存在，检查是否已激活（通过检查该包的任何工具是否已注册）
                    val packageTools =
                        packageManager.getPackageTools(packName)?.tools ?: emptyList()
                    val isAdviceTool = packageTools.any { it.advice && it.name == toolNamePart }
                    val isPackageActivated = packageTools
                        .filter { !it.advice }
                        .any { toolHandler.getToolExecutor("$packName:${it.name}") != null }

                    if (isAdviceTool) {
                        "Tool '$toolNamePart' is an advice-only entry in package '$packName' and is not executable."
                    } else if (isPackageActivated) {
                        // 包已激活但工具不存在
                        "Tool '$toolNamePart' does not exist in tool package '$packName'. Please use the 'use_package' tool and specify package name '$packName' to list all available tools in this package."
                    } else {
                        // 包未激活
                        "Tool package '$packName' is not activated. Auto-activation was attempted but failed, or tool '$toolNamePart' does not exist. Please use 'use_package' with package name '$packName' to check available tools."
                    }
                }
            }

            else -> {
                // 检查是否直接把包名当作工具名调用了
                val isPackageName = packageManager.getAvailablePackages().containsKey(toolName)
                if (isPackageName) {
                    "Error: '$toolName' is a tool package, not a tool. Please use the 'use_package' tool with package name '$toolName' to activate this package before using its tools."
                } else {
                    "Tool '${toolName}' is unavailable or does not exist. If this is a tool inside a package, call it using the 'packName:toolName' format."
                }
            }
        }
    }

}

