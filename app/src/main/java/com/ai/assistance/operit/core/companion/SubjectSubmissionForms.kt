package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.core.memory.DailyMemoryContract
import com.ai.assistance.operit.core.memory.DailyMemoryIndex
import com.ai.assistance.operit.core.memory.DailyMemoryMaintenance
import com.ai.assistance.operit.core.memory.DailyMemoryRevisionReview
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.core.memory.DailyMemoryThreads
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Prepared input sheets, not another writer. Every completed sheet still goes through
 * its original tool/reducer, source proof, receipt and version checks. */
internal object SubjectSubmissionForms {
    val tools = setOf("companion_internal_state", "companion_memory", "companion_life", "companion_diary",
        "companion_library", "companion_todo", "companion_schedule", "companion_explore")
    const val instructions = "填写前可用原工具action=form、operation=具体操作取得小表；id指定原记录，details可给family/date，life.experience可给situation=true、cues=true或follow_up=waiting/received/released。系统提供身份、编号和已读版本；填写template和真实依据，按submit提交。空白/null是待填；不要为通过校验删除本意。表过期须重读，不能擅自抬高版本。"

    fun decorate(prompts: List<ToolPrompt>): List<ToolPrompt> = prompts.map { p ->
        if (p.name !in tools) p else p.copy(
            parametersStructured=p.parametersStructured.orEmpty().map { parameter ->
                if(parameter.name=="action") parameter.copy(description=parameter.description+"；form按operation取得待填小表和规则") else parameter
            } + listOf(
                ToolParameterSchema(name="operation",type="string",description="action=form时选择本工具的具体操作；不填返回表目录",required=false),
                ToolParameterSchema(name="details",type="string",description="form 可选 JSON 字段有 family、date、situation。重复日程可选 frequency 取得对应字段。原操作按其契约填写",required=false)
            ).filter { extra -> p.parametersStructured.orEmpty().none { it.name==extra.name } })
    }
    private fun obj(vararg keys: String) = JSONObject().apply { keys.forEach { put(it,JSONObject.NULL) } }
    private fun id()=UUID.randomUUID().toString()
    private fun checkOperation(op: String, names: Collection<String>) =
        SubjectContracts.expect(op in names, "operation", "ENUM_VALUE",
            "未知表格。action=form 不填 operation 可查看目录。可选：${names.joinToString("|")}")
    private fun answer(template: JSONObject, submit: String, fields: String, host: JSONObject=JSONObject()) = JSONObject()
        .put("template",template).put("submit",submit).put("fields",fields).put("host",host).put("guide",instructions)
        .put("notice","这是一张待填写的表，不是已提交或已采用。原话、感受和理解由你写；原入口继续检查来源、版本、权限和真实回执。")

    fun prepare(context: Context, actor: String, chat: String, tool: AITool): JSONObject {
        require(tool.name in tools)
        fun arg(name: String)=tool.parameters.firstOrNull { it.name==name }?.value?.takeIf { it.isNotBlank() }
        val operation=arg("operation")
        val target=arg("id")
        val details=arg("details")?.let {
            if (tool.name == "companion_memory") DailyMemoryContract.parse(it) else SubjectContracts.parseObject(it,"details")
        } ?: JSONObject()
        val result=when(tool.name) {
            "companion_internal_state" -> state(context,actor,chat,operation,target,details)
            "companion_memory" -> memory(context,actor,operation,target)
            "companion_life" -> life(context,actor,operation,target,details)
            else -> simple(context,actor,chat,tool.name,operation,target)
        }
        if (tool.name == "companion_memory") {
            if (result.toString().length > DailyMemoryContract.RESPONSE_CHARS)
                throw DailyMemoryContract.Issue("details", "记忆表超过单次预算，请用原入口核对内容，不截断原话。")
        } else SubjectContracts.expect(result.toString().length <= SubjectContracts.JSON_CHARS, "details", "INPUT_SIZE",
            "本条表格与当前内容过长，先按原入口分页读取，不能截断原意")
        return result.put("identity",JSONObject().put("assistant",actor).put("chat",chat).put("owned_by_host",true))
    }
    // IDs come only from the host frame. Never attach material bodies or choose
    // which evidence supports a subjective statement on the model's behalf.
    internal fun sourceChoices(frame: InternalStateFrame): JSONObject = JSONObject()
        .put("events", JSONArray(frame.eventIds.toList()))
        .put("materials", JSONObject(frame.materialSources.mapValues { (_, raw) -> JSONObject(raw).optString("type") }))

    internal fun deliveredVersion(frame: InternalStateFrame, kind: String, target: String): Int? =
        frame.interactionMembers["$kind:$target"] ?: frame.materialSources.values.mapNotNull { raw ->
            val loc = JSONObject(raw).optJSONObject("locator")
            if (loc?.optString("kind") == kind && loc.optString("id") == target)
                loc.optInt("version").takeIf { it > 0 } else null
        }.maxOrNull()

    private fun requiredId(target: String?, hint: String): String =
        target ?: throw InternalStateReportIssue("input", "id", "QUERY_ID_REQUIRED", hint)

    internal fun episodeTemplate(key: String, version: Int) =
        obj("category_ref","intensity","importance","long_term_impact","understanding","reason")
            .put("id",key).put("op","appraise").put("expected_version",version)
            .put("attention",JSONObject.NULL).put("status",JSONObject.NULL).put("basis",JSONObject.NULL).put("evidence",JSONArray())
            // Empty arrays explicitly remove associations. Omit them on an update.
            .apply { if (version == 0) put("objects",JSONArray()).put("goals",JSONArray()) }

    private fun state(context: Context, actor: String, chat: String, op: String?, target: String?, options: JSONObject): JSONObject {
        val operations=listOf("episodes.appraise","foundation","life.experience","life.direction","inner.propose","inner.adopt","inner.discard","decisions","action_feedback","unions","rest","dream","dream_understanding","attention_config")
        if(op==null) return JSONObject().put("operations",JSONArray(operations)).put("guide",instructions)
        checkOperation(op, operations)
        val frame=requireNotNull(ToolExecutionManager.currentToolRuntimeContext()?.subjectFrame) { "没有本轮状态帧，不能制作可提交的状态表" }
        require(frame.roleId==actor && frame.chatId==chat)
        val section=when { op.startsWith("life.")->"life"; op.startsWith("inner.")->"inner"; op.startsWith("episodes.")->"episodes"; else->op }
        val key=target ?: id()
        fun version(kind: String): Int {
            if(target==null) return 0
            val readVersion = deliveredVersion(frame, kind, target)
            return readVersion ?: throw InternalStateReportIssue("input","id","MEMBER_NOT_DELIVERED",
                "先 get section=$kind 和原 id 读取记录再取表。新建请省略 id。")
        }
        val row=when(op) {
            "episodes.appraise" -> episodeTemplate(key, version("episode"))
            "foundation" -> {
                val foundation = requiredId(target, "填基础驱力或求生欲的完整 id，用 get section=foundation id=drive 或 need 查目录")
                val current = frame.foundationVersions[foundation] ?: throw InternalStateReportIssue("input","id","MEMBER_NOT_DELIVERED",
                    "先 get section=foundation 并用完整 id 读取实际版本，仅驱力和求生欲可更新")
                obj("value","reason").put("id",foundation).put("expected_version",current).put("evidence",JSONArray())
            }
            "life.experience", "life.direction" -> obj("text","scope","uncertainty","status","retention").put("kind",op.substringAfter('.'))
                .put("id",key).put("expected_version",version(op.substringAfter('.'))).put("evidence",JSONArray())
            "inner.propose" -> {
                val family=SubjectContracts.choice(options,"family",InnerStructure.families,"details.family")
                val record=obj("kind","description").put("id",key).put("family",family).put("status","active")
                val required=when(family) {
                    "drive"->listOf("direction"); "need"->listOf("level"); "desire"->listOf("parent_ref","object_ref")
                    "emotion","sentiment","feeling"->listOf("unresolved","current_state")
                    "relation"->listOf("object_ref","label","understanding","feeling")
                    "preference"->listOf("aspect","orientation","horizon","ownership","context","exceptions")
                    else->emptyList()
                }
                required.forEach { record.put(it,JSONObject.NULL) }
                if(family in CategoryEvents.families) record.put("time_rule",obj("curve"))
                obj("origin","reason").put("op","propose").put("id",id()).put("record",record)
                    .put("expected_version",if(target==null) 0 else frame.innerVersions[target]
                        ?: throw InternalStateReportIssue("input","id","MEMBER_NOT_DELIVERED","先读取原inner记录，再按已读编号取表")).put("evidence",JSONArray())
            }
            "inner.adopt","inner.discard" -> {
                val candidateId = requiredId(target, "用 get section=inner_pending 查候选，将候选编号填入 id")
                SubjectContracts.expect(candidateId in frame.innerPending, "id", "MEMBER_NOT_DELIVERED",
                    "先读取确切候选及全文，不能在本轮临时取得跨轮采用资格")
                val candidate=requireNotNull(InnerStructure.candidate(InternalStateStore(context).read(actor),candidateId)) { "候选已不存在，请重新查询 inner_pending" }
                require(InnerStructure.hash(candidate)==frame.innerPending[candidateId]) { "候选已改变，不能采用旧表" }
                obj("reason").put("op",op.substringAfter('.')).put("id",candidateId).also { a ->
                    if(op=="inner.adopt" && candidate.getJSONObject("record").getString("family") in setOf("personality","self_knowledge","value","stance"))
                        a.put("development",obj("account").put("candidate_hash",InnerStructure.hash(candidate)).put("before_version",candidate.getInt("expected_version")).put("anchors",JSONArray()))
                }
            }
            "decisions" -> obj("meaning","status").put("id",key).put("expected_version",version("decision")).put("evidence",JSONArray()).put("intention_refs",JSONArray())
            "action_feedback" -> obj("action_id","meaning","result_source").put("id",key).put("expected_version",version("feedback")).put("evidence",JSONArray())
            "unions" -> obj("interpretation","decision","status").put("id",key).put("expected_version",version("union")).put("members",JSONArray()).put("objects",JSONArray()).put("effects",JSONArray()).put("evidence",JSONArray())
            "attention_config" -> obj("long_term","short_term","old","mode").put("expected_version",
                SubjectConcerns.config(InternalStateStore(context).read(actor)).getInt("version"))
            "rest" -> {
                val current = CategoryEvents.row(InternalStateStore(context).read(actor),"rest","current")
                val version = current?.getInt("version") ?: 0
                SubjectContracts.expect(current == null || deliveredVersion(frame, "rest", "current") == version,
                    "id", "MEMBER_NOT_DELIVERED", "先 get section=rest id=current 读取当前休息状态，再取表。")
                obj("state","meaning").put("expected_version",version).put("evidence",JSONArray())
            }
            "dream" -> obj("title","content").put("sources",JSONArray())
            "dream_understanding" -> obj("dream_source","meaning","feeling").put("id",key).put("expected_version",version("dream_understanding")).put("objects",JSONArray()).put("evidence",JSONArray())
            else -> error("未知状态表操作")
        }
        if (op == "life.experience" && (options.optBoolean("situation") || options.optBoolean("cues") || options.has("follow_up"))) {
            val original = target?.let { CategoryEvents.row(InternalStateStore(context).read(actor), "experience", it) }
            experienceFields(row, options, original?.getJSONObject("content"))
        }
        val report=JSONObject().put("frame_id",frame.id).put("updates",JSONArray()).put("create",JSONArray())
            .put(section,if(section in setOf("rest","dream","attention_config")) row else JSONArray().put(row))
        val topic=when(section) { "episodes"->"episodes"; "inner"->"inner"; "life"->"life"; "decisions","action_feedback"->"action"; "rest","dream","dream_understanding"->"rest"; "attention_config"->"concerns"; else->section }
        return answer(report,"最终正常响应只附一份<operit_state_report>完整报告</operit_state_report>，多张表合入同一报告；不在工具中提前采用。",
            SubjectContracts.query(topic).getString("contract"),JSONObject().put("frame_id",frame.id)
                .apply {
                    if (row.has("id")) put("generated_id",key)
                    if (op == "inner.propose") put("candidate_id",row.getString("id"))
                    if (op == "action_feedback") {
                        val actions = JSONObject()
                        frame.materialSources.forEach { (ref, raw) ->
                            val material = JSONObject(raw)
                            if (material.optString("type") == "actual_operation")
                                actions.put(ref, material.getJSONObject("locator").getString("action_id"))
                        }
                        put("action_ids_by_result_source", actions)
                    }
                }
                .put("source_choices", sourceChoices(frame))
                .put("evidence_guide", "按事实选events中的事件ID或materials的键。事件查原文用get section=source id=事件ID。材料不是事件，不猜编号。"))
    }
    internal fun experienceFields(row: JSONObject, options: JSONObject, original: JSONObject?) {
        if (options.optBoolean("situation") || options.optBoolean("cues")) {
            val summary = original?.optJSONObject("situation_summary")
            if (summary == null) row.put("situation", JSONObject.NULL)
            if (options.optBoolean("situation") || summary == null || summary.getInt("similar") == 0 && summary.getInt("contrast") == 0)
                row.put("development", obj("kind", "event_id", "observation", "bearing"))
            if (options.optBoolean("cues")) row.put("cues", JSONArray().put(JSONObject.NULL))
        }
        if (!options.has("follow_up")) return
        val state = SubjectContracts.choice(options, "follow_up", ExperienceFollowUp.states, "details.follow_up")
        val prior = original?.optJSONObject("follow_up")
        val patch = JSONObject().put("state", state)
        row.put("follow_up", patch)
        if (prior == null) {
            SubjectContracts.expect(state != "received", "id", "FOLLOW_UP_ORIGIN", "先读取这次承诺或分享的原跟进记录。")
            patch.put("kind", JSONObject.NULL)
            if (original?.has("purpose") != true) row.put("purpose", JSONObject.NULL)
            if (!row.has("development") && original?.optJSONObject("development")?.optString("kind") != "occurrence")
                row.put("development", obj("kind", "event_id", "observation"))
        } else if (state == "received") {
            row.put("development", obj("kind", "observation").put("event_id", prior.getString("event_id"))
                .put("source_anchor", obj("evidence", "quote")))
        } else if (prior.has("feedback_version")) {
            row.put("development", obj("kind", "observation").put("event_id", prior.getString("event_id")))
        }
    }
    private fun memory(context: Context, actor: String, op: String?, target: String?): JSONObject {
        if (op == null) return JSONObject().put("operations", JSONArray(DailyMemoryContract.formOperations))
            .put("guide", DailyMemoryContract.formGuide)
        fun requiredTarget(hint: String) = target ?: throw DailyMemoryContract.Issue("id", hint)
        fun sheet(template: JSONObject, fields: String, action: String = op, submitId: String? = null): JSONObject {
            val submit = "companion_memory action=$action" + (if (submitId != null) " id=$submitId" else "") +
                "；template 填入 details，提交时不传 operation"
            val host = JSONObject().put("action", action)
            if (submitId != null) host.put("id", submitId)
            return answer(template, submit, fields, host)
        }
        if (target != null && op in setOf("save", "quick_save", "discard_batch", "review_resume", "repair_index"))
            throw DailyMemoryContract.Issue("id", "此表不接收顶层 id。修订正式记忆用 operation=update 加 uuid，单条草稿用 review_decision 加草稿编号。")
        val template=when(op) {
            "quick_save" -> return sheet(obj("quote"),
                "填当前用户消息中唯一的逐字原话，系统自动定位并保存。歧义时延长引文。", "save")
            "discard_batch" -> return sheet(obj("reason").put("decision","discard").put("draft_ids",JSONArray()),
                "先review_batch用compact=true核对，draft_ids填1到100个原版草稿ID或包含draft_id和expected_version的对象。", "review_decision")
            "maintenance_decision" -> {
                // A lookup without id is a schema request. Never guess which outstanding task was read.
                val decision = if (target == null) obj("expected_version", "decision", "reason")
                    else DailyMemoryMaintenance(context).decisionTemplate(actor, target)
                return sheet(decision, DailyMemoryMaintenance.decisionGuide, submitId = target).apply {
                    if (target == null) {
                        getJSONObject("host").put("id", JSONObject.NULL)
                        put("submit", "companion_memory action=maintenance_decision，顶层 id 填 maintenance_item 返回的任务 id，expected_version 填该任务的 version，填好的 template 放入 details。")
                    }
                }
            }
            "maintenance_resume" -> {
                val key = requiredTarget("先查 maintenance_status，顶层 id 用暂停任务的 id")
                DailyMemoryMaintenance(context).requireBlocked(actor, key)
                return sheet(obj("reason"), "核实暂停原因后填 reason（1..800 字符），只恢复这项回顾。", submitId = key)
            }
            "review_resume" -> return sheet(obj("day", "reason"),
                "先查 review_status。day 填暂停整理的日期 YYYY-MM-DD，reason 填恢复依据（1..800 字符）。")
            "repair_index" -> return sheet(obj("reason"),
                "核对 status 和 receipt，reason 写已排除的问题（1..800 字符）。修复索引时不要重存正文。")
            "revision_decision" -> {
                val key = requiredTarget("先查 revision_reviews，再用 revision_review 核对复核任务，顶层 id 用复核任务编号")
                val review = DailyMemoryRevisionReview(context).get(actor, key)
                if (review.getString("state") != "pending") throw DailyMemoryContract.Issue("id", "该复核已完成，请查 revision_review 的原回执")
                val refs = review.getJSONArray("related_state")
                val results = JSONArray()
                val seen = mutableSetOf<Pair<String, String>>()
                for (i in 0 until refs.length()) {
                    val ref = refs.getJSONObject(i)
                    val pair = ref.getString("kind") to ref.getString("id")
                    if (seen.add(pair)) results.put(obj("decision", "version", "reason").put("kind", pair.first).put("id", pair.second))
                }
                return sheet(obj("reason").put("memory_version", review.getInt("current_version")).put("results", results),
                    DailyMemoryRevisionReview.rules, submitId = key)
            }
            "save","update" -> {
                val data = if (op == "update") DailyMemoryIndex(context).detail(actor,
                    requiredTarget("先用 search 核对正式记忆，把 uuid 放在顶层 id"), 0) else null
                val evidence=obj("source","start","quote")
                // Only carry forward an unambiguous citation from this version. Never
                // pick among several, or copy read-only point_id/saved_version into save.
                if (data != null && data.isNull("next_offset")) {
                    val points=data.getJSONArray("evidence")
                    if (points.length()==1) {
                        val point=points.getJSONObject(0)
                        if (point.getInt("saved_version")==data.getInt("version")) {
                            for (key in listOf("source","start","quote")) evidence.put(key,point.get(key))
                        }
                    }
                }
                JSONObject().put("operation_id",id()).put("memory",obj("title","text","kind","importance","layer","protected","state").put("tags",JSONArray()).also { m ->
                    if(data!=null) for(k in listOf("title","text","kind","importance","layer","protected","state","tags")) m.put(k,data.get(k))
                }).put("evidence",JSONArray().put(evidence)).put("reason",JSONObject.NULL)
                    .put("change",if(op=="update") "correction" else "development").also { r ->
                        if(data!=null) r.put("target_uuid",target).put("expected_version",data.getInt("version"))
                    }
            }
            "review_decision", "edit_draft" -> {
                val key = requiredTarget("先用 review_batch 核对草稿，把草稿编号放在顶层 id；批量舍弃请取 discard_batch 表")
                val draft = DailyMemoryStore(context).draft(actor, key)
                if (draft.getString("state") !in setOf("pending", "deferred"))
                    throw DailyMemoryContract.Issue("id", "草稿已经处理，请用 pool_item 核对原回执。")
                val input = obj("reason").put("expected_version", draft.getInt("version"))
                if (op == "review_decision") return sheet(input.put("decision", JSONObject.NULL).put("draft_id", key).put("operations", JSONArray()),
                    "decision 选 publish/link/discard/defer。publish/link 的 operations 填已成功且覆盖全部引用点的操作编号，不能仅凭重叠认定整条入库。defer 另填 after_days 为1到30的整数。")
                val payload = draft.getJSONObject("payload")
                val points = payload.getJSONArray("evidence")
                for (i in 0 until points.length()) {
                    val point = points.getJSONObject(i)
                    points.put(i, JSONObject().put("source", point.getString("source"))
                        .put("start", point.getInt("start")).put("quote", point.getString("quote")))
                }
                return sheet(input.put("payload", payload),
                    "先用 pool_item 核对草稿。只改归拢内容，至少保留一条原来源，原话逐字引用。标题最多160字，正文最多1600字，reason 写修正理由。", submitId = key)
            }
            "thread_save" -> {
                val existing = target?.let { DailyMemoryThreads(context).get(actor, it, 0) }
                val row = obj("title","summary","kind","state","horizon","review_date","carry_today","reason")
                    .put("expected_version", existing?.getInt("version") ?: 0)
                    .put("state_refs", existing?.getJSONArray("state_refs") ?: JSONArray())
                    .put("source_ids", JSONArray()).put("draft_ids", JSONArray())
                return sheet(row, DailyMemoryThreads.rules + "\n新建须关联实际 source_ids 或 draft_ids；更新时这两组编号只追加。state_refs 填原模块已核对的 kind、id、version。", submitId = target ?: id())
            }
            else -> throw DailyMemoryContract.Issue("operation",
                "没有此记忆表。action=form 不填 operation 查目录，支持 ${DailyMemoryContract.formOperations.joinToString("|")}。查阅和重试直接用原 action。")
        }
        return sheet(template, DailyMemoryContract.writingGuide, "save")
    }

    private fun repeatRuleTemplate(existing: JSONObject?, target: String?, options: JSONObject): JSONObject {
        val rule = obj("from", "start", "end", "zone", "frequency", "message").put("id", target ?: id())
        if (existing != null) {
            for (key in listOf("from", "start", "end", "zone", "message", "until", "activity")) {
                if (existing.has(key)) rule.put(key, existing.get(key))
            }
        }
        val frequency = if (options.has("frequency")) SubjectContracts.choice(options, "frequency",
            setOf("daily", "weekly", "interval", "monthly", "yearly", "dates"), "details.frequency")
        else existing?.getString("frequency")
        if (frequency != null) rule.put("frequency", frequency)
        val original = existing?.takeIf { it.getString("frequency") == frequency }
        when (frequency) {
            "weekly" -> rule.put("days", original?.getJSONArray("days") ?: JSONArray())
            "interval" -> rule.put("every", original?.getInt("every") ?: JSONObject.NULL)
            "dates" -> rule.put("dates", original?.getJSONArray("dates") ?: JSONArray())
        }
        return rule
    }

    private fun life(context: Context, actor: String, op: String?, target: String?, options: JSONObject): JSONObject {
        val names=listOf("free_config","free_plan","free_progress","free_edit","free_edit_content","free_resume","free_repeat_save","free_repeat_delete","ack","activity","dream","runtime_wait","sleep_choice","essence_save","essence_confirm")
        if(op==null) return JSONObject().put("operations",JSONArray(names))
        checkOperation(op, names)
        if (options.has("surprise")) require(op == "free_plan" && options.opt("surprise") == true && target == null) {
            "仅新建单次安排可用 surprise=true，编号由系统生成"
        }
        if (op in setOf("free_progress","free_edit","free_edit_content","free_resume","free_repeat_delete","activity","dream")) {
            requiredId(target, when (op) {
                "activity" -> "用 activities 查活动，顶层 id 填活动编号"
                "dream" -> "用 companion_internal_state get section=dream_process 查询，顶层 id 填梦境过程编号"
                "free_repeat_delete" -> "用 free_repeat_status 核对重复规则，顶层 id 填规则编号"
                else -> "用 free_status 核对日期和安排，顶层 id 填 slot_id，details.date 填原日期"
            })
        }
        // An activity, dream or idle choice must not depend on a calendar read.
        val status by lazy {
            val date = options.optString("date").takeIf(String::isNotBlank)
            try { date?.let { java.time.LocalDate.parse(it) } }
            catch (_: java.time.format.DateTimeParseException) {
                throw InternalStateReportIssue("input","details.date","DATE_FORMAT","日期格式为 YYYY-MM-DD")
            }
            PrivateTime(context).status(actor,date,false)
        }
        val plan by lazy { status.optJSONObject("plan") }
        if (op in setOf("free_progress", "free_edit", "free_edit_content", "free_resume")) {
            val items = plan?.optJSONArray("items")
                ?: throw InternalStateReportIssue("input", "details.date", "PLAN_NOT_FOUND", "该日期未找到计划，请用 free_status 核对原日期和时段")
            SubjectContracts.expect((0 until items.length()).any { items.getJSONObject(it).optString("id") == target },
                "id", "SLOT_NOT_FOUND", "请用 free_status 确认这个日期的时段编号")
        }
        val template=when(op) {
            "free_config" -> obj("enabled","start","end","zone").put("expected_version",status.optJSONObject("configuration")?.optInt("version") ?: 0)
            "free_plan" -> {
                val existing = target?.let { key ->
                    plan?.getJSONArray("items")?.objects()?.firstOrNull { it.getString("id") == key }
                }
                val item = if (options.opt("surprise") == true) {
                    obj("start","end","goal").put("activity","other").put("surprise",true)
                } else if (existing != null) {
                    SubjectContracts.expect(!existing.optBoolean("surprise"), "operation", "SURPRISE_EDIT",
                        "请用 free_edit_content 编辑惊喜内容，或用 free_edit 改时间。")
                    // Only fields accepted by free_plan belong in the editable sheet.
                    JSONObject().apply {
                        for (key in listOf("id", "start", "end", "activity", "goal")) put(key, existing.get(key))
                        put("targets", existing.optJSONArray("targets") ?: JSONArray())
                        put("checks", existing.optJSONArray("checks") ?: JSONArray())
                    }
                } else obj("start","end","activity","goal").put("id",target ?: id()).put("targets",JSONArray()).put("checks",JSONArray())
                JSONObject().put("date",status.opt("date") ?: JSONObject.NULL).put("expected_version",plan?.optInt("version") ?: 0)
                    .put("items", JSONArray().put(item))
            }
            "free_progress" -> obj("status","note").put("date",status.opt("date") ?: JSONObject.NULL).put("expected_version",requireNotNull(plan) { "先读取目标日期计划" }.getInt("version"))
                .put("slot_id",requireNotNull(target))
            "free_edit" -> obj("start","end","scope").put("date",status.getString("date"))
                .put("slot_id",requireNotNull(target)).put("expected_version",requireNotNull(plan) { "先读取原日期计划" }.getInt("version"))
            "free_edit_content" -> obj("goal").put("date",status.getString("date"))
                .put("slot_id",requireNotNull(target)).put("expected_version",requireNotNull(plan) { "先读取原日期计划" }.getInt("version"))
            "free_resume" -> JSONObject().put("date",status.getString("date")).put("slot_id",requireNotNull(target))
            "free_repeat_save" -> {
                val saved = CalendarRepeats(context).read(actor)
                val existing = target?.let { key -> saved.getJSONArray("rules").objects().firstOrNull { it.getString("id") == key } }
                JSONObject().put("expected_version", saved.getInt("version"))
                    .put("rule", repeatRuleTemplate(existing, target, options))
            }
            "free_repeat_delete" -> JSONObject().put("expected_version",CalendarRepeats(context).read(actor).getInt("version")).put("id",requireNotNull(target))
            "ack" -> JSONObject().put("ids",JSONArray())
            "activity" -> {
                val activity = CompanionStore(context).activityRead(actor, "life_activity", requireNotNull(target))
                    ?: throw InternalStateReportIssue("input","id","ACTIVITY_NOT_FOUND","请用 activities 读取原活动编号")
                // Every live model request increments the executing row. A version
                // from the previous tool turn would always reject its checkpoint.
                obj("choice","note").apply {
                    if (activity.optString("phase") != "executing") put("expected_version",activity.getInt("version"))
                }
            }
            "dream","sleep_choice" -> obj("choice","note")
            "runtime_wait" -> obj("note").put("minutes","")
            "essence_save","essence_confirm" -> {
                val current=CompanionStore(context).activityRead(actor,"private_time_essence","current")
                JSONObject().put("expected_version",current?.optInt("version") ?: 0).apply {
                    if(op=="essence_save") { put("text",JSONObject.NULL); put("source_actions",JSONArray()); put("source_records",JSONArray()) }
                    else put("confirmed",JSONObject.NULL)
                }
            }
            else->error("未知生活表操作")
        }
        val rules = when(op) {
            "free_plan" -> "只改已有安排的目标文字，请用 free_edit_content，填 date、slot_id、expected_version、goal。" +
                "整项编辑已填入已知的回顾范围 targets 和检查时间 checks，旧记录未保存的数组显示 []。明确清空时填 []，回顾活动须至少保留一个 target。" +
                "如指定的 id 不在所选日期，提交会按这个 id 新建。原意是修改时，先用 free_status 核对日期和 id。\n" + PrivateTimePolicy.help
            "free_repeat_save" -> "rule.from 与可选 until 填 YYYY-MM-DD，start、end 填本地时间，zone 与时间表一致，message 填叫醒留言。" +
                "frequency 选 daily、weekly、interval、monthly、yearly 或 dates。" +
                "weekly 填星期数字数组 days，如 [1,4] 表示周一和周四，取 1 至 7 且不重复。interval 填整数 every，取 1 至 3650 天。" +
                "dates 填日期数组 dates，含 1 至 366 个不重复的 YYYY-MM-DD，在起止日期内。取表时可传 details.frequency 显示对应字段，修改原规则请传顶层 id。"
            "activity" -> "choice=checkpoint|continue|pause|end，note 写本次决定。仅执行中可 checkpoint。可附 motivation、progress、obstacle、next_step 各最多600字。先核对原回执。"
            "dream" -> "choice=resume|retry_step|end，note 写本次决定。只可在同一次睡眠中续接未完成步骤。"
            "ack" -> "ids 填本轮实际读取并已处理的1至64个暂存事件编号，不可重复。"
            "runtime_wait" -> "minutes 必填1至10080的整数。仅明确暂停时填 JSON null，会取消原空闲预约。note 写理由，最多1000字。"
            "sleep_choice" -> "choice=sleep|decline|defer，note 写本次决定。defer 另填 until 为未来毫秒时间戳。睡眠仍需轮末报告采用 rest。"
            else -> PrivateTimePolicy.help+"\n"+CalendarAppointmentChanges.instructions+"\n"+CalendarEventEdits.instructions
        }
        val needsId = op == "activity" || op == "dream"
        return answer(template,"companion_life action=$op；template填入details" + if (needsId) "；另填顶层 id=$target" else "",
            rules, JSONObject().apply { if (needsId) put("id",target) })
    }
    private fun simple(context: Context, actor: String, chat: String, tool: String, op: String?, target: String?): JSONObject {
        val fields=when(tool) {
            "companion_schedule"->mapOf("set" to "minutes purpose","cancel" to "","predict" to "request_id minutes purpose","wake" to "","request_extension" to "","extend_sleep" to "minutes")
            "companion_explore"->mapOf("schedule" to "minutes purpose","pause" to "")
            "companion_library"->mapOf("save" to "title category kind content tags source_path","category" to "category","theme" to "query tags")
            "companion_todo"->mapOf("save" to "title content urgency horizon status details","comment" to "content","submit" to "minutes","feel" to "content","thought" to "content choice minutes parent_id","distill" to "content")
            "companion_diary"->mapOf("save" to "date title text", "delete" to "confirm")
            else->emptyMap()
        }
        if(op==null) return JSONObject().put("operations",JSONArray(fields.keys.toList()))
        checkOperation(op, fields.keys)
        val template=JSONObject().put("action",op)
        fields.getValue(op).split(' ').filter(String::isNotBlank).forEach { template.put(it,JSONObject.NULL) }
        if (tool == "companion_todo" && op in setOf("comment","submit","distill"))
            requiredId(target, "先用 list 核对待办，顶层 id 填目标待办编号")
        if (target != null && op in setOf("save","comment","submit","thought","distill")) template.put("id",target)
        if (tool == "companion_todo" && op == "save" && target != null) {
            val board = com.ai.assistance.operit.core.tasks.TaskBoard(context, CompanionStore(context).scope(chat,actor),false)
            template.put("details", JSONObject().put("expected_version", board.get(target).getInt("version")))
        }
        if (tool == "companion_todo" && op == "thought") {
            if (target != null) template.remove("parent_id")
            val frame = ToolExecutionManager.currentToolRuntimeContext()?.subjectFrame
            if (frame != null && frame.roleId == actor && frame.chatId == chat) {
                val available = frame.materialSources.filterValues { raw -> SubjectOrigins.origin(JSONObject(raw), actor, chat) != null }
                return answer(template.put("evidence", JSONArray()),
                    "companion_todo action=thought；evidence 用实际来源编号的 JSON 数组，可省略。",
                    "带 id 修改原念头。新分支只填已读的 parent_id 和新内容。choice 选 now、sink、pause 或 drop。",
                    JSONObject().put("source_choices", sourceChoices(frame.copy(materialSources=available))))
            }
        }
        if (tool == "companion_diary" && op == "delete") {
            requiredId(target, "先用 get 核对日记及当前版本，顶层 id 填日记编号")
            template.put("id", target).put("confirm", false)
        }
        if(tool=="companion_diary" && target!=null) template.put("expected_version",AssistantRoom(context,actor).diary(target).getLong("version"))
        val guide = when {
            op == "delete" && tool == "companion_diary" -> "仅本人日记。核对当前 id 和 expected_version 后，确定删除才把 confirm 改为 true。"
            op == "predict" -> "request_id 用本轮 prediction.ticket，minutes 填1至30的整数，purpose 最多500字。已预约成功不重复提交。"
            op == "save" && tool == "companion_library" -> "必填 title、category、kind。新建还需 content 或 source_path。移动分类时，未填正文和标签会保留。"
            op == "save" && tool == "companion_todo" -> "新建需 title。更新只填要改的项，保留 details.expected_version。details 作为 JSON 对象参数提交。"
            op == "distill" -> "仅已完成待办可沉淀。content 写实际收获，保存到资料库后移除原待办。"
            else -> "按本工具对应字段说明填写。请核对实际回执。"
        }
        return answer(template,"使用原工具$tool，template的各项作为顶层参数提交，未填的可选参数省略，不传 null。",guide)
    }
}
