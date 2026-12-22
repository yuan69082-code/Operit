package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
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
                ToolParameterSchema(name="details",type="string",description="form可选JSON：family/date/situation；原操作按其契约填写",required=false)
            ).filter { extra -> p.parametersStructured.orEmpty().none { it.name==extra.name } })
    }
    private fun obj(vararg keys: String) = JSONObject().apply { keys.forEach { put(it,JSONObject.NULL) } }
    private fun id()=UUID.randomUUID().toString()
    private fun answer(template: JSONObject, submit: String, fields: String, host: JSONObject=JSONObject()) = JSONObject()
        .put("template",template).put("submit",submit).put("fields",fields).put("host",host).put("guide",instructions)
        .put("notice","这是一张待填写的表，不是已提交或已采用。原话、感受和理解由你写；原入口继续检查来源、版本、权限和真实回执。")

    fun prepare(context: Context, actor: String, chat: String, tool: AITool): JSONObject {
        require(tool.name in tools)
        fun arg(name: String)=tool.parameters.firstOrNull { it.name==name }?.value?.takeIf { it.isNotBlank() }
        val operation=arg("operation")
        val target=arg("id")
        val details=arg("details")?.let { SubjectContracts.parseObject(it,"details") } ?: JSONObject()
        val result=when(tool.name) {
            "companion_internal_state" -> state(context,actor,chat,operation,target,details)
            "companion_memory" -> memory(context,actor,operation,target)
            "companion_life" -> life(context,actor,operation,target,details)
            else -> simple(context,actor,chat,tool.name,operation,target)
        }
        require(result.toString().length<=SubjectContracts.JSON_CHARS) { "本条表格与当前内容过长，先按原入口分页读取，不能截断原意" }
        return result.put("identity",JSONObject().put("assistant",actor).put("chat",chat).put("owned_by_host",true))
    }
    // IDs come only from the host frame. Never attach material bodies or choose
    // which evidence supports a subjective statement on the model's behalf.
    internal fun sourceChoices(frame: InternalStateFrame): JSONObject = JSONObject()
        .put("events", JSONArray(frame.eventIds.toList()))
        .put("materials", JSONObject(frame.materialSources.mapValues { (_, raw) -> JSONObject(raw).optString("type") }))

    internal fun deliveredVersion(frame: InternalStateFrame, kind: String, target: String): Int? =
        frame.interactionMembers["$kind:$target"] ?: frame.materialSources.values.firstNotNullOfOrNull { raw ->
            val loc = JSONObject(raw).optJSONObject("locator")
            if (loc?.optString("kind") == kind && loc.optString("id") == target)
                loc.optInt("version").takeIf { it > 0 } else null
        }

    private fun state(context: Context, actor: String, chat: String, op: String?, target: String?, options: JSONObject): JSONObject {
        val operations=listOf("episodes.appraise","foundation","life.experience","life.direction","inner.propose","inner.adopt","inner.discard","decisions","action_feedback","unions","rest","dream","dream_understanding","attention_config")
        if(op==null) return JSONObject().put("operations",JSONArray(operations)).put("guide",instructions)
        require(op in operations) { "operation不在状态表目录中" }
        val frame=requireNotNull(ToolExecutionManager.currentToolRuntimeContext()?.subjectFrame) { "没有本轮状态帧，不能制作可提交的状态表" }
        require(frame.roleId==actor && frame.chatId==chat)
        val section=when { op.startsWith("life.")->"life"; op.startsWith("inner.")->"inner"; op.startsWith("episodes.")->"episodes"; else->op }
        val key=target ?: id()
        fun version(kind: String): Int {
            if(target==null) return 0
            val readVersion = deliveredVersion(frame, kind, target)
            return requireNotNull(readVersion) { "先get section=$kind id=${target}完整读取原记录，再取得表格；不能猜版本" }
        }
        val row=when(op) {
            "episodes.appraise" -> obj("category_ref","intensity","importance","long_term_impact","understanding","reason").put("id",key)
                .put("op","appraise").put("expected_version",version("episode")).put("objects",JSONArray()).put("goals",JSONArray())
                .put("attention",JSONObject.NULL).put("status",JSONObject.NULL).put("basis",JSONObject.NULL).put("evidence",JSONArray())
            "foundation" -> obj("value","reason").put("id",requireNotNull(target)).put("expected_version",
                requireNotNull(frame.foundationVersions[target]) { "先读取foundation实际版本" }).put("evidence",JSONArray())
            "life.experience", "life.direction" -> obj("text","scope","uncertainty","status","retention").put("kind",op.substringAfter('.'))
                .put("id",key).put("expected_version",version(op.substringAfter('.'))).put("evidence",JSONArray())
            "inner.propose" -> {
                val family=SubjectContracts.choice(options,"family",InnerStructure.families)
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
                    .put("expected_version",if(target==null) 0 else requireNotNull(frame.innerVersions[target]) { "先读取原inner记录" }).put("evidence",JSONArray())
            }
            "inner.adopt","inner.discard" -> {
                requireNotNull(target); require(target in frame.innerPending) { "先读取确切候选及全文；不能在本轮临时取得跨轮采用资格" }
                val candidate=requireNotNull(InnerStructure.candidate(InternalStateStore(context).read(actor),target))
                require(InnerStructure.hash(candidate)==frame.innerPending[target]) { "候选已改变，不能采用旧表" }
                obj("reason").put("op",op.substringAfter('.')).put("id",target).also { a ->
                    if(op=="inner.adopt" && candidate.getJSONObject("record").getString("family") in setOf("personality","self_knowledge","value","stance"))
                        a.put("development",obj("account").put("candidate_hash",InnerStructure.hash(candidate)).put("before_version",candidate.getInt("expected_version")).put("anchors",JSONArray()))
                }
            }
            "decisions" -> obj("meaning","status").put("id",key).put("expected_version",version("decision")).put("evidence",JSONArray()).put("intention_refs",JSONArray())
            "action_feedback" -> obj("action_id","meaning","result_source").put("id",key).put("expected_version",version("feedback")).put("evidence",JSONArray())
            "unions" -> obj("interpretation","decision","status").put("id",key).put("expected_version",version("union")).put("members",JSONArray()).put("objects",JSONArray()).put("effects",JSONArray()).put("evidence",JSONArray())
            "attention_config" -> obj("long_term","short_term","old","mode").put("expected_version",
                SubjectConcerns.config(InternalStateStore(context).read(actor)).getInt("version"))
            "rest" -> obj("state","meaning").put("expected_version",CategoryEvents.row(InternalStateStore(context).read(actor),"rest","current")?.getInt("version") ?: 0).put("evidence",JSONArray())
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
            SubjectContracts.query(topic).getString("contract"),JSONObject().put("frame_id",frame.id).put("generated_id",key)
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
        if(op==null) return JSONObject().put("operations",JSONArray(listOf("save","quick_save","update","review_decision","discard_batch","thread_save")))
        if (op == "update" && target == null)
            throw com.ai.assistance.operit.core.memory.DailyMemoryContract.Issue("id", "先用 search 核对正式记忆，把 uuid 放在顶层 id")
        if (op == "review_decision" && target == null)
            throw com.ai.assistance.operit.core.memory.DailyMemoryContract.Issue("id", "先用 review_batch 核对草稿，把草稿编号放在顶层 id；批量舍弃请取 discard_batch 表")
        val store=com.ai.assistance.operit.core.memory.DailyMemoryStore(context)
        val template=when(op) {
            "quick_save" -> return answer(obj("quote"), "companion_memory action=save，template填入details",
                "填当前用户消息中唯一的逐字原话，系统自动定位并保存。歧义时延长引文。")
            "discard_batch" -> return answer(obj("reason").put("decision","discard").put("draft_ids",JSONArray()),
                "companion_memory action=review_decision，template填入details",
                "先review_batch用compact=true核对，draft_ids填1到100个原版草稿ID或包含draft_id和expected_version的对象。")
            "save","update" -> {
                val data=if(op=="update") com.ai.assistance.operit.core.memory.DailyMemoryIndex(context).detail(actor,requireNotNull(target),0) else null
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
            "review_decision" -> obj("decision","reason").put("draft_id",requireNotNull(target))
                .put("expected_version",store.draft(actor,target).getInt("version")).put("operations",JSONArray())
            "thread_save" -> obj("title","summary","kind","state","horizon","review_date","carry_today","reason")
                .put("expected_version",if(target==null) 0 else com.ai.assistance.operit.core.memory.DailyMemoryThreads(context).get(actor,target,0).getInt("version"))
                .put("state_refs",JSONArray()).put("source_ids",JSONArray()).put("draft_ids",JSONArray())
            else->error("未知记忆表操作")
        }
        return answer(template,"companion_memory action=${if(op=="update") "save" else op}；template填入details" + if(op=="thread_save") "，id=${target ?: id()}" else "",
            when (op) {
                "save", "update" -> com.ai.assistance.operit.core.memory.DailyMemoryContract.writingGuide
                "thread_save" -> com.ai.assistance.operit.core.memory.DailyMemoryThreads.rules
                else -> "decision 选 publish/link/discard/defer。publish/link 的 operations 填已成功且覆盖全部引用点的操作编号，不能仅凭重叠认定整条入库。defer 另填 after_days 为1到30的整数。"
            })
    }
    private fun life(context: Context, actor: String, op: String?, target: String?, options: JSONObject): JSONObject {
        val names=listOf("free_config","free_plan","free_progress","free_edit","free_edit_content","free_resume","free_repeat_save","free_repeat_delete","ack","activity","dream","runtime_wait","sleep_choice","essence_save","essence_confirm")
        if(op==null) return JSONObject().put("operations",JSONArray(names))
        require(op in names)
        if (options.has("surprise")) require(op == "free_plan" && options.opt("surprise") == true && target == null) {
            "仅新建单次安排可用 surprise=true，编号由系统生成"
        }
        val private=PrivateTime(context); val status=private.status(actor,options.optString("date").takeIf(String::isNotBlank),false)
        val plan=status.optJSONObject("plan")
        val template=when(op) {
            "free_config" -> obj("enabled","start","end","zone").put("expected_version",status.optJSONObject("configuration")?.optInt("version") ?: 0)
            "free_plan" -> JSONObject().put("date",status.opt("date") ?: JSONObject.NULL).put("expected_version",plan?.optInt("version") ?: 0)
                .put("items",JSONArray().put(if (options.opt("surprise") == true) {
                    obj("start","end","goal").put("activity","other").put("surprise",true)
                } else obj("start","end","activity","goal").put("id",target ?: id()).put("targets",JSONArray()).put("checks",JSONArray())))
            "free_progress" -> obj("status","note").put("date",status.opt("date") ?: JSONObject.NULL).put("expected_version",requireNotNull(plan) { "先读取目标日期计划" }.getInt("version"))
                .put("slot_id",requireNotNull(target))
            "free_edit" -> obj("start","end","scope").put("date",status.getString("date"))
                .put("slot_id",requireNotNull(target)).put("expected_version",requireNotNull(plan) { "先读取原日期计划" }.getInt("version"))
            "free_edit_content" -> obj("goal").put("date",status.getString("date"))
                .put("slot_id",requireNotNull(target)).put("expected_version",requireNotNull(plan) { "先读取原日期计划" }.getInt("version"))
            "free_resume" -> JSONObject().put("date",status.getString("date")).put("slot_id",requireNotNull(target))
            "free_repeat_save" -> JSONObject().put("expected_version",CalendarRepeats(context).read(actor).getInt("version"))
                .put("rule",obj("from","start","end","zone","frequency","message").put("id",target ?: id()))
            "free_repeat_delete" -> JSONObject().put("expected_version",CalendarRepeats(context).read(actor).getInt("version")).put("id",requireNotNull(target))
            "ack" -> JSONObject().put("ids",JSONArray())
            "activity","dream","sleep_choice" -> obj("choice","note")
            "runtime_wait" -> obj("minutes","note")
            "essence_save","essence_confirm" -> {
                val current=CompanionStore(context).activityRead(actor,"private_time_essence","current")
                JSONObject().put("expected_version",current?.optInt("version") ?: 0).apply {
                    if(op=="essence_save") { put("text",JSONObject.NULL); put("source_actions",JSONArray()); put("source_records",JSONArray()) }
                    else put("confirmed",JSONObject.NULL)
                }
            }
            else->error("未知生活表操作")
        }
        return answer(template,"companion_life action=$op；template填入details；原记录id=${target.orEmpty()}",PrivateTimePolicy.help+"\n"+CalendarAppointmentChanges.instructions+"\n"+CalendarEventEdits.instructions+
            "\nactivity.choice=continue|pause|end；dream.choice=resume|retry_step|end；ack.ids只填实际处理过的事件；runtime_wait.minutes=1..10080或null暂停。")
    }
    private fun simple(context: Context, actor: String, chat: String, tool: String, op: String?, target: String?): JSONObject {
        val fields=when(tool) {
            "companion_schedule"->mapOf("set" to "minutes purpose","cancel" to "","wake" to "","request_extension" to "","extend_sleep" to "minutes")
            "companion_explore"->mapOf("schedule" to "minutes purpose","pause" to "")
            "companion_library"->mapOf("save" to "title category kind content tags","category" to "category","theme" to "query tags")
            "companion_todo"->mapOf("save" to "title content urgency horizon status details","comment" to "content","submit" to "minutes","feel" to "content","thought" to "content choice minutes parent_id")
            "companion_diary"->mapOf("save" to "date title text")
            else->emptyMap()
        }
        if(op==null) return JSONObject().put("operations",JSONArray(fields.keys.toList()))
        require(op in fields) { "operation不在本工具表目录内" }
        val template=JSONObject().put("action",op)
        fields.getValue(op).split(' ').filter(String::isNotBlank).forEach { template.put(it,JSONObject.NULL) }
        if(target!=null) template.put("id",target)
        if (tool == "companion_todo" && op == "thought") {
            val frame = ToolExecutionManager.currentToolRuntimeContext()?.subjectFrame
            if (frame != null && frame.roleId == actor && frame.chatId == chat) return answer(template.put("evidence", JSONArray()),
                "companion_todo action=thought；evidence 用实际来源编号的 JSON 数组，可省略。", "带 id 修改原念头；新分支只填已读的 parent_id 和新内容。choice 选 now、sink、pause 或 drop。",
                JSONObject().put("source_choices", sourceChoices(frame)))
        }
        if(tool=="companion_diary" && target!=null) template.put("expected_version",AssistantRoom(context,actor).diary(target).getLong("version"))
        return answer(template,"使用原工具$tool，template的各项作为参数提交，原权限与成功回执继续生效。","按本工具对应字段说明填写；不能把计划、等待或失败改写成已经完成。")
    }
}
