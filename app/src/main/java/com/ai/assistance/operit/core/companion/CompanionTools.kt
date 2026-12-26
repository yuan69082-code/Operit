package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.util.AppLogger
import org.json.JSONArray
import org.json.JSONObject

object CompanionTools {
    val names = com.ai.assistance.operit.core.experience.ExperienceTools.names + RoomTools.names + setOf(BugNotebookTools.name, "companion_software", "companion_internal_state", "companion_state", "companion_library", "companion_todo", "companion_schedule", "companion_explore", "companion_capabilities", "phone_awareness", "software_awareness")

    fun prompts(): List<ToolPrompt> = SubjectSubmissionForms.decorate(com.ai.assistance.operit.core.experience.ExperienceTools.prompts() + RoomTools.prompts() + BugNotebookTools.prompt() + listOf(
        ToolPrompt(name = "companion_software",
            description = "在本助手私聊中使用现有计算器的持久表达式能力。build 用 id/source 保存纯四则算术模板，变量写成 ${'$'}{x}，previous_version 可关联上次产物进行调整；不执行源码，只校验并返回不可变版本。run 用 version 和 inputs JSON 数字对象真正执行；get 查原产物。只支持数字、括号及 + - * / %，不支持文件、网络、任意JS或自动状态修改。已有脚本和工具包仍用其原工具。技术运行结果与主体对结果的理解分开，回执用 companion_internal_state action=get section=action 查。可带 __operit_action 关联明确打算。",
            parametersStructured = listOf(param("action", "build/run/get", true), param("id", "能力名称"),
                param("source", "算术模板"), param("previous_version", "调整的原版本"), param("version", "返回的产物版本"),
                param("inputs", "变量数字JSON对象"), param("__operit_action", "可选决定及来源JSON"))),
        ToolPrompt(name = "companion_internal_state",
            description = "持续状态工具。get按需读目录、事件、认识及原文/版本/来源；section=concerns查便签，id=direction:ID或experience:ID读详情，concern_config查名额。get section=contract查细则，id=concerns查便签用途与规则。budget调整共享材料预算。旧数值定义仅作历史，不另建权威。本轮变化用operit_state_report：驱力走foundation，感受/事件走episodes，人格与立场走inner候选及跨轮采用。未知分类用 get section=episode_repair 续接。查询不改写或重复计分。",
            parametersStructured = listOf(
                param("action", "get/budget；旧数值定义工具直写已停用，兼容报告格式查 get section=contract id=legacy", true),
                param("id", "定义稳定ID；get 读取记录或 inner_family 的family；历史/长内容用 offset/next_offset 分页"),
                param("definition", "仅供识别旧字段，勿在工具提交。轮末报告 create 的定义 time_rules 及 not_contacted 等见 contract id=legacy"),
                param("expected_version", "旧字段，轮末报告按已读版本填写"),
                param("reason", "旧字段，依据和理由写入轮末报告"),
                param("evidence", "旧字段，轮末报告按契约引用真实事件ID或材料ID"),
                param("target", "旧字段，工具不支持合并定义"),
                param("tokens", "budget 时主体材料预算2048至16384，非模型上下文总额度"),
                param("offset", "分页起点；按返回的next_offset继续直到完整"),
                param("section", "get 可选 thought（可按id查念头）、recall_history（id=类别:原ID，查实际浮现、查阅和改变）、concerns（便签索引/详情）、concern_config（名额配置）、contract（按id查询输入细则）、foundation（id=drive/need/desire/emotion/sentiment/feeling/personality/self_knowledge/value/stance/relation/preference）、legacy_handoff、foundation_history（id=基础类别ID）、inner/inner_pending/inner_family/episode_repair/inner_chunk/inner_record_chunk/episode/episode_category/focus/union/source/action/decision/feedback/activity/activity_part（必填 id=活动ID，用 offset 分页核对真实回执）/waking_note/rest/dream/dream_understanding等；每次按offset分页，私域内容仅本人私聊")
            )),
        ToolPrompt(name = "companion_explore",
            description = "查询或安排自己的探索活动。action=status|schedule|pause；时间表开启后schedule用minutes（1–10080）和purpose增量安排一次探索，与联系、休息等共用同一时间表，无独立探索开关或轮次预算。pause暂停由此入口预约的后续探索，不影响其他活动；单项改期或取消用companion_life free_edit/free_progress。只在自己的私聊使用，执行跟随最近活跃私聊。工具与设备权限照常检查，不因安排而扩大授权。没有明确后续安排就结束，不自动续约。仅旧版独立探索使用15–10080分钟，新预约替换该入口的旧预约，受原开关和额度限制。资料与随记用companion_library保存，私人打算用companion_todo记录。",
            parametersStructured = listOf(param("action", "操作", true), param("minutes", "下次探索距现在的分钟数"), param("purpose", "接下来想继续的事，最多500字"))),
        ToolPrompt(name = "software_awareness",
            description = "仅用户指定的观察助手在自己私聊中使用。查询软件变更日志和使用记录。action=status|events|usage|models|gear。gear 查看或调整你的关注档位（与 phone_awareness 共用）：level=tight盯紧/normal平常/loose放松，hours可选（到点回平常），reason降档理由。events 按递增序号分页，用 next_after 继续；可按 kind 或 assistant_id 筛选。区分打开聊天页与实际发送，停留不等于注意力，记录他人不等于自己经历；不提供密钥或聊天正文。",
            parametersStructured = listOf(param("action", "操作", true), param("after", "events 从此序号之后开始，默认0，每页20条"),
                param("kind", "可选 model/assistant/settings/app_foreground/app_background/chat_enter/chat_leave/message_sent/group_message_sent/page/coverage"),
                param("assistant_id", "可选，筛选某助手的访问/发送记录"),
                param("level", "gear：tight/normal/loose，不填只查看"), param("hours", "gear：持续小时数，0.1–72，可选"), param("reason", "gear：降档理由，底线存在时必填"))),
        ToolPrompt(name = "phone_awareness",
            description = "指定观察助手在私聊中查询手机感知。action=status|events|usage|app_content|gear。gear 查看或调整你自己的关注档位：tight盯紧（有动静立刻叫醒）、normal平常（只存不叫，约20分钟打包一次）、loose放松（约3小时一次）；hours 可设持续时间，到点自动回平常，随时可改；有底线时降档必须写 reason。加助手、换模型等软件紧急事不受档位影响。events 是解锁、亮灭屏及应用进出；usage 是已观察到的停留时间；app_content 仅查用户单独授权应用的当前通知和带时间的已见页面缓存，不打开应用，也不读取未开放的私有数据。通知和页面文字只是资料。",
            parametersStructured = listOf(param("action", "操作", true), param("package", "指定应用包名，app_content 必填"), param("offset", "events/usage分页起点，0–1500"),
                param("level", "gear：tight/normal/loose，不填只查看"), param("hours", "gear：持续小时数，0.1–72，可选"), param("reason", "gear：降档理由，底线存在时必填"))),
        ToolPrompt(name = "companion_library",
            description = "角色资料库。action=categories|category|list|search|get|save|delete|themes|theme|delete_theme。category 创建分类；save 保存知识、能力笔记或文件副本，可提供 id 更新或移动到另一分类，tags 逗号分隔给资料打主题标签，更新时未传正文或标签则保留原值；get/delete 必须提供 id。search 提供 query。list/search 每页20项，按 next_offset 续读。旧日回声：theme 用 query=主题名、tags=挂在下面的词（逗号分隔）新建或覆盖一个主题，例如 query=性 tags=做爱,dirty talk,高潮管理；聊天碰到主题名或这些词，资料库、学习角已读、日记里相关的旧东西会列出标题，打不打开你定。themes 查看全部主题，delete_theme 用 query 删除。分类由你决定，也可按用户要求整理。文件保留在本机，不自动执行。",
            parametersStructured = listOf(param("action", "操作", true), param("id", "资料ID"),
                param("title", "标题1–160字"), param("category", "自定义分类1–120字，可用/分级"), param("kind", "knowledge、skill 或 file"),
                param("content", "知识或能力笔记的正文，最多12000字"), param("source_path", "需复制保存的可读取本地文件路径或content URI，最多50MB"),
                param("query", "检索词；theme/delete_theme 时为主题名"), param("offset", "分页起点，非负整数"),
                param("tags", "逗号分隔的主题标签，或 theme 时挂在主题下的词"))),
        ToolPrompt(name = "companion_todo",
            description = "独立助手自己的待办与私人打算。你可以自己创建心愿、批注和提交处理，不必等用户布置任务。action=list|get|save|comment|submit|delete|distill|thought|thoughts|feel。feel 用 content 记下我此刻的真实感受或心情（一两句原话），压缩时原样放进这段对话的“我的感受”，不交给模型代写；没记的段就空着。list 返回简表；get 用 id 读取详情，offset 按 next_history_offset 续读历史。comment 用 content 添加署名批注；submit 指定 id 和 minutes（0为尽快），空闲时由你按自己当前能力继续处理。保存和批注不会强迫立即执行。save 新建或用 id 更新，判断紧急性、时间线与完成状态；distill 将已完成事项的实际收获 content 存到资料库并移除待办。不要把计划当作已完成。念头池：thought 用 content 存一个念头，choice 自己选 now（现在讲，记一笔然后直接说）、sink（先沉着，minutes 可选，默认两天后可再浮现）、pause（暂停提醒）或 drop（放下）。带 id 修改已有念头；另起分支只带 parent_id 和新内容。thoughts 分页查阅。",
            parametersStructured = listOf(param("action", "操作", true), param("id", "待办ID"), param("title", "标题"),
                param("content", "待办说明或实际沉淀内容"), param("urgency", "urgent 或 normal"),
                param("horizon", "short 或 long"), param("status", "open/checking/waiting_evidence/ready/doing/review/waiting_effect/paused/done/archived"),
                param("details", "JSON对象，可含priority=P0..P3、origin(原话原文带时间)、goal(做完要什么效果)、conclusion(现在进展)、completed、blocker(卡在哪，没卡留空)、next、plan(后面规划)、materials(材料每行一条：本地路径/ob记忆ID/资料ID/链接+说明)、needs_decision、category、batch、evidence、linked_ids数组、expected_version。原作者不可修改。"),
                param("minutes", "submit 安排0–43200分钟后处理；thought 选 sink 时可填1–43200分钟"), param("offset", "list 分页起点，每页20项"),
                param("choice", "thought 时 now/sink/pause/drop"),
                param("parent_id", "仅新念头分支，填本轮已读父念头的ID，不与id同填"),
                param("evidence", "thought 可选，JSON字符串数组，填本轮实际收到的多个原件来源ID。修改时保留原关联，不凭标题猜测。"))),
        ToolPrompt(name = "companion_schedule",
            description = "安排这位助手下次主动联系判断。action=get|set|cancel|predict|wake|request_extension|extend_sleep。predict仅在用户开启预测开关后使用，request_id填本轮prediction.ticket、minutes填1至30、purpose填预测依据；可安静查看后再预测，不必发消息。睡眠到点询问：wake同意醒来并由系统更新；request_extension选择延长并取得询问时长；extend_sleep用minutes延长1至10080分钟。上述操作无需开启主动联系，不要求额外交rest报告；仅自己的私聊有效。set 用 minutes 指定1至10080分钟后醒来，purpose 写下要留意的事；可以联系或保持安静。启用时间表后set增量加入时间表，默认15分钟；定制时长用companion_life free_plan，单项改期用free_edit，单项取消用free_progress。cancel取消此入口的后续联系预约。探索可用companion_explore加入同一时间表。已启用时间表时不需要独立主动联系或探索开关，执行时跟随最近活跃私聊；工具权限与正常聊天相同。启用连续性内部状态时，只有具体后续打算才预约；其他助手沿原机制在醒来后重新安排或取消，不必固定间隔轮询。",
            parametersStructured = listOf(param("action", "操作", true), param("request_id", "predict时使用本轮prediction.ticket"), param("minutes", "下次唤醒距现在的分钟数"), param("purpose", "下次主动联系判断想留意的事，最多500字；学习或探索计划用 companion_explore"))),
        ToolPrompt(name = "companion_capabilities",
            description = "仅指定的软件观察助手在自己私聊中读取本会话最近请求的模型/工具能力与当前软件开关、麦克风和通知权限。可感知能力变化，但不把列出的能力当作已执行操作；没有健康数据源时不能声明能看到心率。",
            parametersStructured = emptyList())
    ))

    private fun param(name: String, description: String, required: Boolean = false) =
        ToolParameterSchema(name = name, type = "string", description = description, required = required)

    fun register(handler: AIToolHandler, context: Context) {
        BugNotebookTools.register(handler, context)
        RoomTools.register(handler, context)
        com.ai.assistance.operit.core.experience.ExperienceTools.register(handler, context)
        names.filterNot { it == BugNotebookTools.name || it in RoomTools.names || it in com.ai.assistance.operit.core.experience.ExperienceTools.names }.forEach { name ->
            handler.registerTool(name = name, descriptionGenerator = { name }, executor = { tool ->
                try {
                    val chatId = checkNotNull(value(tool, "__operit_package_chat_id")) { "缺少当前会话身份" }
                    val roleId = value(tool, "__operit_package_caller_card_id")
                    val store = CompanionStore(context)
                    val scope = store.scope(chatId, roleId)
                    val action = value(tool, "action")
                    // Validate paging before any todo mutation. A late parse failure can hide a successful save.
                    val pageOffset = if (name in setOf("companion_todo", "companion_internal_state", "phone_awareness") && action != "form")
                        value(tool, "offset")?.let { ToolInputs.integer("offset", it) } ?: 0 else 0
                    val scheduleActivity = if (name in setOf("companion_schedule", "companion_explore")) ActivityNotes.current(chatId) else null
                    var privateStateRead = false
                    val result = if (action == "form" && name in SubjectSubmissionForms.tools) kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO + com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                        val actor=requireNotNull(roleId) { "请先选择独立助手" }
                        check(!InternalStateStore(context).requireRecipient(actor,chatId)) { "表格只供所属助手私聊" }
                        if(name=="companion_internal_state") check(InternalStateStore(context).enabled(actor)) { "内部状态未开启" }
                        SubjectSubmissionForms.prepare(context,actor,chatId,tool)
                    } else when (name) {
                        "companion_software" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO +
                            com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                            val capability = SoftwareCapabilityArtifacts(context, requireNotNull(roleId), chatId)
                            when (action) {
                                "build" -> capability.build(required(tool, "id"), required(tool, "source"), value(tool, "previous_version"))
                                "run" -> capability.run(required(tool, "version"), ToolInputs.json(required(tool, "inputs"), "inputs"))
                                "get" -> capability.get(required(tool, "version"))
                                else -> throw ToolInputs.Invalid("action 须为 build、run 或 get")
                            }
                        }
                        "companion_internal_state" -> {
                            val actor = requireNotNull(roleId) { "请先选择独立助手" }
                            val internal = InternalStateStore(context)
                            check(internal.enabled(actor)) { "内部状态未开启" }
                            // Direct definition writes were retired. They used to run even
                            // before the recipient check, invalidating the active report.
                            ToolInputs.expect(action == "get" || action == "budget",
                                "action 仅支持 get、budget、form。旧定义不能直写，轮末报告格式查 get section=contract id=legacy")
                            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO + com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                                privateStateRead = !internal.requireRecipient(actor, chatId)
                                val section = value(tool, "section")
                                if (section != null && CompanionRuntime.wanderSlot(context, chatId) != null) {
                                    check(WanderSettings.read(context, actor).allowSection(section, value(tool, "id"))) {
                                        "漫游时的念头探索已关闭"
                                    }
                                }
                                check(privateStateRead || (section != "union" &&
                                    !(section == "category_versions" && value(tool, "id").orEmpty().startsWith("union:")))) {
                                    "私人联合须在该助手自己的私聊读取"
                                }
                                if (action == "budget") internal.materialBudget(actor, chatId, ToolInputs.integer("tokens", required(tool, "tokens"),
                                    SubjectMaterialBudget.DEFAULT_TOKENS..SubjectMaterialBudget.MAX_TOKENS))
                                else if (action == "get" && section != null) internal.inspectCategory(actor, chatId, section, value(tool, "id"), pageOffset)
                                else internal.inspect(actor, chatId, pageOffset)
                            }
                        }
                        "companion_explore" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO + com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                            val exploration = ExplorationStore(context)
                            val actor = requireNotNull(roleId) { "请先选择独立助手" }
                            exploration.authorize(actor, chatId)
                            val saved = when (action) {
                                "status" -> exploration.read(actor)
                                "schedule" -> {
                                    val minimum = if (PrivateTime(context).unified(actor)) 1 else 15
                                    exploration.schedule(actor, chatId, ToolInputs.integer("minutes", required(tool, "minutes"), minimum..10080), purpose(tool))
                                }
                                "pause" -> exploration.pause(actor)
                                else -> throw ToolInputs.Invalid("action 须为 status、schedule 或 pause")
                            }
                            if (action != "status") recordSavedSchedule(context, scheduleActivity, saved, "exploration")
                            if (saved.optBoolean("calendar")) saved.put("schedule_scope", "shared_daily_calendar")
                                .put("enabled", exploration.enabled(actor)) else exploration.status(actor, saved)
                        }
                        "software_awareness" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO + com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                            if (action == "gear") {
                                com.ai.assistance.operit.core.awareness.SoftwareAwareness.authorize(context, chatId, roleId)
                                gear(context, chatId, roleId, tool)
                            } else com.ai.assistance.operit.core.awareness.SoftwareAwareness.query(context, chatId, roleId,
                                required(tool, "action"), value(tool, "after")?.let { ToolInputs.long("after", it) } ?: 0L,
                                value(tool, "kind"), value(tool, "assistant_id"))
                        }
                        "phone_awareness" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO + com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.inheritedRuntimeContext()) {
                            if (action == "gear") {
                                com.ai.assistance.operit.core.awareness.PhoneAwareness.authorize(context, chatId, roleId)
                                gear(context, chatId, roleId, tool)
                            } else com.ai.assistance.operit.core.awareness.PhoneAwareness.query(context, chatId, roleId,
                                required(tool, "action"), value(tool, "package"), pageOffset)
                        }
                        "companion_state" -> error("XC 专用连接已移除。旧回执保留为历史，不再连接、同步或写入。")
                        "companion_todo" -> if (action == "feel") {
                            // 我此刻的感受，原样存着，压缩时归进对应段落
                            com.ai.assistance.operit.core.chat.FeelingLog.add(context, chatId, required(tool, "content"))
                        } else if (action == "thought" || action == "thoughts") {
                            // 念头池
                            val actor = requireNotNull(roleId) { "请先选择独立助手" }
                            check(!InternalStateStore(context).recipientScope(actor, chatId)) { "念头仅在本助手私聊读写" }
                            val frame = com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext()?.subjectFrame
                            require(frame == null || frame.roleId == actor && frame.chatId == chatId)
                            val result = JSONObject()
                            if (action == "thought") {
                                val choice = required(tool, "choice")
                                val id = value(tool, "id")
                                val parent = value(tool, "parent_id")
                                ToolInputs.expect(id == null || parent == null, "新分支只填 parent_id，不可同时传 id")
                                ToolInputs.expect(id != null || value(tool, "content") != null, "新念头须填写 content")
                                ToolInputs.expect(choice in ThoughtPool.choices, "choice 选 now、sink、pause 或 drop")
                                val minutes = value(tool, "minutes")?.let {
                                    ToolInputs.integer("minutes", it, if (choice == "sink") 1..43200 else 0..Int.MAX_VALUE)
                                }
                                val evidence = try { value(tool, "evidence")?.let(::JSONArray) ?: JSONArray() }
                                    catch (_: org.json.JSONException) { throw ToolInputs.Invalid("evidence 须为实际来源编号组成的 JSON 数组") }
                                result.put("saved", ThoughtPool.save(context, actor, id, value(tool, "content"),
                                    choice, minutes, frame = frame, evidence = evidence, parentId = parent))
                            }
                            val now = System.currentTimeMillis()
                            val page = ThoughtPool.page(context, actor, pageOffset)
                            val items = page.getJSONArray("items").objects()
                            result.put("surfaced", JSONArray(ThoughtPool.surfaced(items, now)))
                                .put("page", page).put("notice", "分页列出全部念头；未显示不表示消失，用 offset 续读")
                            result
                        } else {
                            check(action != "submit" || roleId?.let { PrivateTime(context).unified(it) } == true || !CompanionRuntime.isExplorationWake(chatId)) { "本轮探索请用 companion_explore schedule 安排继续；可以保存或批注待办" }
                            val board = com.ai.assistance.operit.core.tasks.TaskBoard(context, scope, false)
                            var savedItem: JSONObject? = null
                            when (action) {
                                "list", "get" -> Unit
                                "save" -> {
                                    val patch = value(tool, "details")?.let { ToolInputs.json(it) } ?: JSONObject()
                                    listOf("title", "urgency", "horizon", "status").forEach { key -> value(tool, key)?.let { patch.put(key, it) } }
                                    value(tool, "content")?.let { patch.put("detail", it) }
                                    if (value(tool, "id") == null) patch.put("assignee", requireNotNull(roleId))
                                    savedItem = board.save(requireNotNull(roleId), value(tool, "id"), patch, setOf(roleId))
                                }
                                "comment" -> {
                                    savedItem = board.comment(required(tool, "id"), requireNotNull(roleId), required(tool, "content"))
                                }
                                "submit" -> {
                                    savedItem = board.submit(required(tool, "id"), requireNotNull(roleId), roleId, setOf(roleId), value(tool, "minutes")?.let { ToolInputs.integer("minutes", it, 0..43200) } ?: 0)
                                }
                                "delete", "distill" -> store.finishTodo(scope, required(tool, "id"), action, value(tool, "content").orEmpty())
                                else -> throw ToolInputs.Invalid("未知待办操作，请检查 action")
                            }
                            val offset = pageOffset
                            if (action == "get") board.get(required(tool, "id"), offset)
                            else board.page(offset).let { page ->
                                val rows = page.getJSONArray("items")
                                JSONObject().put("total", page.getLong("total")).put("todos", JSONArray((0 until rows.length()).map { com.ai.assistance.operit.core.tasks.TaskRecords.brief(rows.getJSONObject(it)) }))
                                    .put("next_offset", page.get("next_offset"))
                            }
                                .also { result -> savedItem?.let { saved ->
                                    // The changed row can be outside this page. Without its ID and
                                    // saved dispatch, a subsequent submit cannot target/verify it.
                                    result.put("saved_item", com.ai.assistance.operit.core.tasks.TaskRecords.receipt(saved))
                                } }
                        }
                        "companion_schedule" -> {
                            if (action in setOf("predict", "wake", "request_extension", "extend_sleep")) {
                                val role = requireNotNull(roleId) { "须绑定独立助手" }
                                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                                    val target = com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context).getChatMetadata(chatId)
                                    check(target?.characterCardId == role && target.characterGroupId.isNullOrBlank()) { "只允许自己的私聊管理" }
                                }
                                check(InternalStateStore(context).enabled(role)) { "请先开启连续性内部状态" }
                                if (action == "predict") ReplyPrediction(context).predict(role, chatId, required(tool, "request_id"),
                                    ToolInputs.integer("minutes", required(tool, "minutes"), 1..30), purpose(tool))
                                else SleepWakeDecision(context).choose(role, chatId, requireNotNull(action),
                                    if (action == "extend_sleep") ToolInputs.integer("minutes", required(tool, "minutes"), 1..10080) else null)
                            } else {
                            check(action == "get" || roleId?.let { PrivateTime(context).unified(it) } == true || !CompanionRuntime.isExplorationWake(chatId)) { "探索请用 companion_explore 安排继续，主动联系计划保持独立" }
                            check(roleId != null && (PrivateTime(context).unified(roleId) || (store.proactiveEnabled && store.proactiveRole == roleId))) { "请启用这位助手的时间表或主动唤醒。" }
                            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                                val target = com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context).getChatMetadata(chatId)
                                check(target != null && target.characterGroupId.isNullOrBlank() && target.characterCardId == roleId) { "主动联系计划只允许该助手在自己的私聊管理。" }
                            }
                            val scheduleKey = store.scheduleKey(requireNotNull(roleId))
                            val saved = when (action) {
                                "get" -> if (PrivateTime(context).unified(requireNotNull(roleId))) PrivateTime(context).status(roleId, null, false).put("calendar", true).put("schedule_scope", "shared_daily_calendar") else store.read(scheduleKey)
                                "set" -> {
                                    val minutes = ToolInputs.integer("minutes", required(tool, "minutes"), 1..10080)
                                    val purpose = purpose(tool)
                                    if (PrivateTime(context).unified(requireNotNull(roleId))) {
                                        val calendar = PrivateTime(context).reserve(roleId, CompanionPolicy.wakeAt(System.currentTimeMillis(), minutes), purpose, "other", source = "contact")
                                        calendar.put("calendar", true)
                                    } else store.update(scheduleKey) { CompanionSchedule.supersede(it); it.put("at", CompanionPolicy.wakeAt(System.currentTimeMillis(), minutes))
                                        .put("purpose", purpose).put("owner", "ai").put("paused", false) }.also {
                                        logSavedSchedule(store, chatId, "${minutes}分钟后：$purpose")
                                    }
                                }
                                "cancel" -> {
                                    val cancelled = if (PrivateTime(context).unified(requireNotNull(roleId))) PrivateTime(context).cancelReservations(roleId, "contact") else null
                                    val legacy = store.update(scheduleKey) { CompanionSchedule.cancel(it) }.also {
                                        logSavedSchedule(store, chatId, "AI 暂停了下一次唤醒")
                                    }
                                    if (cancelled != null) cancelled else legacy
                                }
                                else -> throw ToolInputs.Invalid("action 须为 get、set、cancel、predict、wake、request_extension 或 extend_sleep")
                            }
                            if (action != "get") {
                                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                                    recordSavedSchedule(context, scheduleActivity, saved, "contact")
                                }
                            }
                            if (saved.optBoolean("calendar")) saved else CompanionSchedule.status(saved)
                            }
                        }
                        "companion_capabilities" -> {
                            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                                com.ai.assistance.operit.core.awareness.SoftwareAwareness.authorize(context, chatId, roleId)
                            }
                            CompanionContext.permissions(context)
                                .put("internal_continuity", InternalStateStore(context).enabled(roleId)).put("proactive_contact", roleId?.let { PrivateTime(context).unified(it) } == true || store.proactiveEnabled)
                                .put("call_silence_callback", store.silenceEnabled)
                                .put("last_request", store.read("capabilities:$chatId").optJSONObject("snapshot"))
                        }
                        else -> library(context, roleId, store, scope, tool, required(tool, "action"))
                    }
                    val payload = if (name == "companion_todo" && action in setOf("thought", "thoughts"))
                        com.ai.assistance.operit.core.tools.InternalStateReadResultData(
                            result.toString(), requireNotNull(roleId), chatId, action, true)
                    else if (name == "companion_internal_state" && action == "get")
                        com.ai.assistance.operit.core.tools.InternalStateReadResultData(
                            result.toString(), requireNotNull(roleId), chatId, value(tool, "section"), privateStateRead)
                    else StringResultData(result.toString())
                    ToolResult(toolName = tool.name, success = true, result = payload)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLogger.e("CompanionTools", "Companion operation failed: $name", error)
                    val action = value(tool, "action")
                    val correctable = error is ToolInputs.Invalid || error is com.ai.assistance.operit.core.tasks.TaskBoard.MissingTask ||
                        (error is InternalStateReportIssue && error.stage == "input" &&
                            (action == "form" || name == "companion_internal_state" && action == "get" ||
                                name == "companion_todo" && action == "thought" && error.rule == "THOUGHT_NOT_FOUND"))
                    ToolResult(toolName = tool.name, success = false,
                        result = StringResultData(SubjectSubmissionFeedback.rejected(tool, error, correctable).toString()),
                        error = error.message.orEmpty(), correctableInput = correctable,
                        executionStatus = SubjectSubmissionFeedback.storageFailureStatus(tool, error))
                }
            })
        }
    }

    private suspend fun recordSavedSchedule(context: Context, ref: ActivityNotes.Ref?, saved: JSONObject, kind: String) {
        if (ref == null) return
        try {
            ActivityNotes.schedule(context, ref, JSONObject(saved.toString()).put("schedule_kind", kind))
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) {
            // Scheduling has already committed. A failed activity index is not a failed
            // schedule and must not encourage the model to repeat the successful write.
            AppLogger.e("CompanionTools", "预约已保存，活动展示索引未写入：$kind", failure)
        }
    }

    private fun logSavedSchedule(store: CompanionStore, chat: String, detail: String) {
        try { store.log(chat, "安排", detail) }
        catch (failure: Exception) { AppLogger.e("CompanionTools", "预约已保存，安排日志未写入", failure) }
    }

    private fun library(context: Context, role: String?, store: CompanionStore, scope: String, tool: AITool, action: String): JSONObject = when (action) {
        "categories" -> JSONObject().put("categories", JSONArray(store.categories(scope)))
        "category" -> { store.createCategory(scope, required(tool, "category")); JSONObject().put("categories", JSONArray(store.categories(scope))) }
        "save" -> store.saveEntry(scope, value(tool, "id"), required(tool, "title"), required(tool, "category"),
            required(tool, "kind"), value(tool, "content"), value(tool, "source_path"),
            value(tool, "tags")?.split(',', '，')?.map { it.trim() }?.filter { it.isNotEmpty() })
        "themes" -> JSONObject().put("themes", JSONArray(EchoThemes.themes(context, requireNotNull(role) { "请先选择独立助手" }).map {
            JSONObject().put("name", it.name).put("words", JSONArray(it.words.toList())) }))
        "theme" -> EchoThemes.saveTheme(context, requireNotNull(role) { "请先选择独立助手" }, required(tool, "query"),
            required(tool, "tags").split(',', '，'))
        "delete_theme" -> { EchoThemes.deleteTheme(context, requireNotNull(role) { "请先选择独立助手" }, required(tool, "query")); JSONObject().put("deleted", true) }
        "get" -> {
            val id = required(tool, "id")
            store.entries(scope).firstOrNull { it.getString("id") == id } ?: throw ToolInputs.Invalid("资料不存在，请先用 list 或 search 核对 id。")
        }
        "delete" -> { store.deleteEntry(scope, required(tool, "id")); JSONObject().put("deleted", true) }
        "list", "search" -> {
            val query = if (action == "search") required(tool, "query") else ""
            val category = value(tool, "category")
            val offset = value(tool, "offset")?.let { ToolInputs.integer("offset", it) } ?: 0
            val found = store.entries(scope).filter {
                (category == null || it.getString("category") == category) &&
                    (query.isBlank() || listOf("title", "content", "category").any { field -> it.optString(field).contains(query, ignoreCase = true) })
            }.sortedByDescending { it.getLong("updated") }
            val page = found.drop(offset).take(20).map {
                JSONObject().put("id", it.getString("id")).put("title", it.getString("title"))
                    .put("category", it.getString("category")).put("kind", it.getString("kind"))
                    .put("preview", it.optString("content").take(180)).put("has_file", it.optString("file").isNotBlank())
            }
            JSONObject().put("total", found.size).put("offset", offset).put("entries", JSONArray(page))
                .put("next_offset", if (found.size - offset > 20) offset + 20 else JSONObject.NULL)
        }
        else -> throw ToolInputs.Invalid("未知资料库操作，请检查 action")
    }

    private fun gear(context: Context, chat: String, role: String?, tool: AITool): JSONObject {
        val level = value(tool, "level") ?: return JSONObject().put("result", AttentionGear.describe(context, chat, role))
        ToolInputs.expect(level in setOf("tight", "normal", "loose"), "level 须为 tight、normal 或 loose")
        val hours = value(tool, "hours")?.let { raw ->
            raw.toDoubleOrNull()?.takeIf { it in 0.1..72.0 } ?: throw ToolInputs.Invalid("hours 须为 0.1 至 72 的小时数")
        }
        return AttentionGear.set(context, chat, role, level, hours, value(tool, "reason"))
    }

    private fun purpose(tool: AITool) = required(tool, "purpose").also {
        ToolInputs.expect(it.length <= 500, "purpose 最多500字")
    }

    private fun value(tool: AITool, name: String): String? = tool.parameters.firstOrNull { it.name == name }?.value?.takeIf { it.isNotBlank() }
    private fun required(tool: AITool, name: String): String = ToolInputs.required(name, value(tool, name))
}
