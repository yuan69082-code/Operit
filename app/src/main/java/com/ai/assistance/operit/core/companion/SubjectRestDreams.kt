package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Private generated experience, adopted by the existing report transaction. There is no
 * timer, device-state inference, public message, external memory write or model call here. */
internal object SubjectRestDreams {
    val kinds = setOf("rest", "dream", "dream_understanding")
    val privateKinds = kinds + setOf("dream_process", "dream_step")
    /** Provenance IDs/types, never psychological keywords. Derived descriptions inherit
     * private provenance; publishing them requires a separate normal expression decision. */
    fun privateProvenance(value: Any?): Boolean = when (value) {
        is JSONObject -> value.optBoolean("subject_private_material") ||
            value.optString("type") in setOf("dream_not_reality", "subject_rest", "subject_dream_understanding") ||
            value.optString("storage_kind") in privateKinds ||
            value.has("owner") && value.has("version") && value.optString("kind") in privateKinds ||
            value.keys().asSequence().any { privateProvenance(value.opt(it)) }
        is JSONArray -> (0 until value.length()).any { privateProvenance(value.opt(it)) }
        is String -> privateKinds.any { value.startsWith("material:$it:") } || value.startsWith("material:dream_index:")
        else -> false
    }
    fun publicMaterial(value: JSONObject): JSONObject {
        fun scrub(v: Any): Any = when (v) {
            is JSONArray -> JSONArray((0 until v.length()).map { scrub(v.get(it)) })
            is JSONObject -> {
                val direct = v.optBoolean("subject_private_material") || v.optString("storage_kind") in privateKinds ||
                    listOf("evidence", "bindings", "source_bindings", "material_bindings", "before", "after", "origins")
                        .any { privateProvenance(v.opt(it)) }
                if (direct) JSONObject().put("private_material_omitted", true).also { out ->
                    for (key in listOf("id", "version", "at")) if (v.has(key)) out.put(key, v.get(key))
                }
                else JSONObject().also { out -> v.keys().forEach { out.put(it, scrub(v.get(it))) } }
            }
            else -> v
        }
        return scrub(value) as JSONObject
    }
    fun requested(report: JSONObject) = report.has("rest") || report.has("dream") || report.has("dream_understanding")

    private fun text(row: JSONObject, key: String, max: Int): String = SubjectContracts.text(row, key, max)
    private fun bindings(data: JSONObject, frame: InternalStateFrame, refs: JSONArray): JSONObject {
        val result = JSONObject()
        SubjectContracts.strings(refs, path = "evidence").forEach { result.put(it, InnerStructure.source(data, frame, it)) }
        return result
    }
    private fun version(old: JSONObject?, action: JSONObject, frame: InternalStateFrame) {
        val expected = old?.getInt("version") ?: 0
        val path = if (old?.optString("storage_kind") == "dream_understanding") "dream_understanding" else "rest"
        if (action.opt("expected_version") !is Number || action.getDouble("expected_version") != expected.toDouble())
            throw InternalStateReportIssue("rest_dream", "$path.expected_version", "STALE_VERSION", "先读取当前记录，再按实际版本提交；原状态保留")
        if (old != null && !frame.materialSources.values.any {
            val source = JSONObject(it)
            val locator = source.optJSONObject("locator")
            source.optString("owner") == frame.roleId && locator?.optString("kind") == old.getString("storage_kind") &&
                locator.optString("id") == old.getString("id") && locator.optInt("version") == expected
        }) throw InternalStateReportIssue("rest_dream", "$path.expected_version", "UNREAD_VERSION",
            "本轮未取得当前私域记录；用companion_internal_state get读取对应section及id后再提交")
    }
    private fun append(data: JSONObject, frame: InternalStateFrame, kind: String, id: String,
                       version: Int, content: JSONObject, now: Long) {
        CategoryEvents.append(data, frame, JSONObject().put("storage_kind", kind).put("id", id)
            .put("parent", "private").put("owner", frame.roleId).put("source_chat", frame.chatId)
            .put("version", version).put("frame_id", frame.id).put("at", now)
            .apply { if (kind == "dream_understanding" && content.optLong("review_at") > 0L) put("review_changed", true) }
            .put("source", "subject_private_report").put("content", content))
    }

    fun apply(data: JSONObject, frame: InternalStateFrame, report: JSONObject, now: Long, dreamTrigger: DreamTrigger): Boolean {
        if (!requested(report)) return false
        var rest = CategoryEvents.row(data, "rest", "current")
        if (report.has("rest")) {
            val change = report.getJSONObject("rest")
            require(change.keys().asSequence().all { it in setOf("expected_version", "state", "meaning", "evidence",
                "mode", "until", "wake_sources", "interruption", "defer_internal", "dream_plan", "consolidation") })
            version(rest, change, frame)
            val state = text(change, "state", 10)
            if (state !in setOf("resting", "awake")) throw InternalStateReportIssue("rest_dream", "rest.state", "ENUM_VALUE",
                "state只可填resting或awake；睡眠通过state=resting、mode=sleep表达。")
            val content = SubjectRestPolicy.adopt(change, rest?.getJSONObject("content"), now, frame.id)
                .put("meaning", text(change, "meaning", Int.MAX_VALUE))
                .put("source_bindings", bindings(data, frame, change.getJSONArray("evidence")))
                .put("device_state_inference", false)
            val prior = rest?.getJSONObject("content")
            if (state == "resting") {
                if (content.optString("mode") == "sleep" && prior?.optString("mode") == "quiet") {
                    content.put("session_id", frame.id).put("started_at", now)
                }
                dreamTrigger.apply(content, prior, data, now)
            }
            if (state == "awake" && prior?.optString("state") == "resting") {
                content.put("previous_rest_version", rest!!.getInt("version"))
            } else if (state == "awake" && prior?.has("previous_rest_version") == true) {
                content.put("previous_rest", prior.getString("previous_rest"))
                    .put("previous_rest_version", prior.getInt("previous_rest_version"))
                    .put("actual_end", prior.getLong("actual_end"))
            }
            append(data, frame, "rest", "current", (rest?.getInt("version") ?: 0) + 1, content, now)
            rest = CategoryEvents.row(data, "rest", "current")
        }
        if (report.has("dream")) {
            require(rest?.getJSONObject("content")?.getString("state") == "resting") { "梦须来自主体已采用的休息选择" }
            val restContent = requireNotNull(rest).getJSONObject("content")
            if (restContent.has("dream_trigger")) throw InternalStateReportIssue("rest_dream", "dream",
                "DREAM_MANAGED_BY_SLEEP", "当前睡眠的梦由已选触发方式生成。此轮报告删除dream字段，可保留rest及其他实际状态变化。")
            val dream = report.getJSONObject("dream")
            require(dream.keys().asSequence().all { it in setOf("title", "content", "sources") })
            val id = "dream-" + InnerStructure.hash(frame.id)
            require(CategoryEvents.row(data, "dream", id) == null)
            val content = JSONObject().put("title", text(dream, "title", 160)).put("content", text(dream, "content", Int.MAX_VALUE))
                .put("reality", "DREAM_NOT_REALITY").put("generated_in_frame", frame.id)
                .put("rest_version", rest.getInt("version")).put("rest_session", restContent.optString("session_id"))
                .put("source_bindings", bindings(data, frame, dream.getJSONArray("sources")))
            // Empty sources are valid: a generated dream has identity, not invented reality evidence.
            append(data, frame, "dream", id, 1, content, now)
        }
        if (report.has("dream_understanding")) {
            require(rest?.getJSONObject("content")?.getString("state") == "awake") { "醒后理解须有主体已采用的醒来选择" }
            val changes = report.getJSONArray("dream_understanding")
            val ids = mutableSetOf<String>()
            val reviews = linkedMapOf<String, JSONObject>()
            for (i in 0 until changes.length()) {
                val change = changes.getJSONObject(i)
                require(change.keys().asSequence().all { it in setOf("id", "expected_version", "dream_source", "meaning", "feeling", "objects", "evidence") + DreamShelf.reviewFields })
                val id = text(change, "id", 64)
                require(ids.add(id))
                val old = CategoryEvents.row(data, "dream_understanding", id)
                version(old, change, frame)
                val sourceId = text(change, "dream_source", 200)
                val source = JSONObject(requireNotNull(frame.materialSources[sourceId]))
                require(source.getString("type") == "dream_not_reality" && source.getString("owner") == frame.roleId)
                val dreamId = source.getJSONObject("locator").getString("id")
                val kind = source.getJSONObject("locator").getString("kind")
                require(kind in setOf("dream", "dream_process"))
                val original = requireNotNull(CategoryEvents.row(data, kind, dreamId))
                require(original.getInt("version") == source.getJSONObject("locator").getInt("version"))
                // The subject is already awake (checked above). Saved fragments of
                // an interrupted/queued dream are valid sources even with stale status.
                val evidence = change.getJSONArray("evidence")
                require(sourceId in SubjectContracts.strings(evidence, path = "evidence"))
                SubjectContracts.strings(SubjectContracts.array(change, "objects"), path = "objects").forEach { require(it in frame.innerObjects) }
                val content = JSONObject(change.toString()).apply { remove("expected_version") }
                    .put("meaning", text(change, "meaning", Int.MAX_VALUE)).put("feeling", text(change, "feeling", Int.MAX_VALUE))
                    .put("dream_id", dreamId).put("dream_version", original.getInt("version"))
                    .put("reality", "WAKING_INTERPRETATION_OF_DREAM_NOT_EXTERNAL_FACT")
                    .put("source_bindings", bindings(data, frame, evidence))
                append(data, frame, "dream_understanding", id, (old?.getInt("version") ?: 0) + 1, content, now)
                DreamShelf.review(reviews["$kind:$dreamId"] ?: original, change, now)?.let { review ->
                    reviews["$kind:$dreamId"] = JSONObject(original.toString()).put("dream_review", review)
                        .put("version", original.getInt("version") + 1).put("frame_id", frame.id)
                }
            }
            reviews.values.forEach { CategoryEvents.append(data, frame, it) }
        }
        return true
    }

    fun material(row: JSONObject): JSONObject {
        val kind = row.getString("storage_kind")
        require(kind in kinds)
        val content = JSONObject(row.getJSONObject("content").toString()).apply { remove("source_bindings") }
        if (kind == "dream") {
            val original = content.getString("content")
            content.put("content", original.take(600)).put("excerpt", original.length > 600)
        }
        return JSONObject().put("id", "material:$kind:${row.getString("id")}:${row.getInt("version")}")
            .put("type", if (kind == "dream") "dream_not_reality" else "subject_$kind")
            .put("owner", row.getString("owner")).put("author", row.getString("owner")).put("at", row.getLong("at"))
            .put("status", "retrieved").put("not_new_occurrence", true).put("private", true)
            .put("text", content.toString()).put("locator", JSONObject().put("kind", kind)
                .put("id", row.getString("id")).put("version", row.getInt("version")))
            .put("retrieval", "companion_internal_state get section=$kind id=${row.getString("id")}")
    }
    /** Current rest is control state needed to adopt waking, not a historical dream dump.
     * Keep the actual version and arrangement in the shared budget; full meaning stays retrievable. */
    fun restControl(row: JSONObject): JSONObject {
        val content = row.getJSONObject("content")
        val brief = JSONObject()
        for (key in listOf("state", "mode", "until", "wake_sources", "interruption", "defer_internal"))
            if (content.has(key)) brief.put(key, content.get(key))
        brief.put("meaning_excerpt", content.optString("meaning").take(160))
        return material(row).put("text", brief.toString()).put("control_state", true).put("excerpt", true)
    }
    fun materials(data: JSONObject, input: String = "", chat: String = ""): List<JSONObject> =
        listOfNotNull(CategoryEvents.row(data, "rest", "current")?.let(::restControl)) +
            SubjectRecall.selected(data, "dream", input, chat, data.optLong("material_query_cursor") * 2).take(2).map { DreamShelf.index(it) } +
            SubjectRecall.selected(data, "dream_understanding", input, chat, data.optLong("material_query_cursor") * 2).take(2).map(::material)

    val instructions = """
        梦境计划字段的位置是报告rest.dream_plan，例如rest:{expected_version,state:"resting",mode:"sleep",wake_sources:["user_message"],meaning,evidence,dream_plan:{theme_mode:"random"}}；dream_plan不能出现在报告最外层。expected_version必须是本轮读取的休息版本。
        [私域休息、梦与醒后承接]
        休息与设备锁屏、断网、进程停止不同。程序恢复不代表你主动醒来。没有有效触发就安静，不需为了持续存在安排空转；自己的具体预约仍可用原schedule。休息不清除愿望、关系或未确认结果，也不统一拒绝交流。
        本助手私聊或已授权后台轮末报告可选 rest:{expected_version,state:"resting|awake",meaning,evidence:[]}；无旧记录expected_version=0，否则先读当前版本。它是你本轮形成的选择，不冒称后台一直在思考。
        resting可选mode="quiet"（没有时长的安静休息）或"sleep"（睡眠，须until毫秒时间或wake_sources结束条件）。until到期系统会询问要不要醒来，用companion_schedule action=wake同意，或request_extension后用extend_sleep和minutes延长；系统负责保存状态。两分钟未回复或本轮未选择延长，按用户设置自动醒来。wake_sources是愿意打断的来源数组：user_message/study/phone/software/task/notification；schedule不是来源，定时醒来使用until，自身预约是否延后使用defer_internal；interruption="buffer|judge|wake"表示暂存/有界判断/按原安排醒来，未选中的普通事件只保存。defer_internal=true允许把自己的内部预约留待醒后重新安排，原截止不改。非到点询问时仍可用rest报告主动醒来或调整休息；到点询问已用工具落实则不重复提交rest旧版本。新入睡按私域设置使用50%随机、主体主动选择或当天强烈刺激三种方式之一。主动选择时，提交dream_plan表示想做梦；另两种方式由系统决定，省略dream_plan会由系统填默认参数，填写只表示偏好的梦境形式。延长沿用本次判定。dream_plan格式为{theme_mode:"single|multiple|random",theme_count?}，steps旧字段仅兼容保存。安排时先选择单主题、多主题或交给抽签；multiple可给theme_count=2..7，省略时随机2..3。系统独立抽短梦3..5次或长梦5..10次、正常/重度以及每段停留/流动/跳跃节奏；有用户数字预设则按指定主体参与次数执行，一次含场景与主体各一次调用。已开始的梦沿用已确定轮数，不重新抽签。每次主体参与配一次场景生成；主体明确结束、醒来或报错仍可停止。场景的end只结束一幕，不能跳过主体。节奏不绑定某个主题。再随机抽取美梦、恐惧、混合、荒诞、日常、冒险、春梦中的类型，独立抽资料为主或状态为主；素材打乱，无来源先后。类型可在经历中变化或维持，不强制按顺序用完。省略theme_mode表示交给抽签。旧theme/tone/form/recall仍保留原记录，新梦不把这些旧字段当指定剧情。每组环境与参与各一次调用，辅助模型只负责环境，主体使用自己的模型参与。consolidation是旧整理范围，保留到醒后再决定；睡眠中不执行整理。清醒回顾整理用companion_life free_status菜单与free_plan安排，可先整理后睡觉。都非必填，不因每次休息自动安排。
        定时睡眠中，一场梦结束十分钟后且距起床超过十分钟时，系统会单独询问是否继续。可接续实际结尾、重新抽签或停止本次睡眠的后续询问。未回答则十分钟后再问，到点醒来优先。醒后可能浮现多场梦，按各自的来源理解。
        系统也可能为某次睡眠提供一次梦境安排，仍走相同参与式流程。已提供的主线、固定素材、主题、程度与长短贯穿整场，侧景只穿插，不替换主线；主体仍可改变行动或结束。新梦开场可由场景模型参考本助手记忆库的一段正式记忆。聊天、摘要、资料、书房日记、阅读随记和待办仅在用户手选固定片段时使用。醒后source_regions只说明取材区块，若感兴趣可自行搜索。梦境原创素材是想象，梦里的待办进展不改变现实待办，梦中情绪的采用仍走既有内部状态报告。
        由触发方式管理的新睡眠通过现有参与式梦境流程生成，不提交dream字段。旧式休息记录继续支持 dream:{title,content,sources:[]}，只保存本轮实际生成的梦。sources可空，梦可自由、荒诞、混合或想象，不要求现实情节证据；不要为了休息凑梦。每轮最多一段，重试不重新生成。梦中行为不是任何人的现实行为，不作为现实指控或已证事实。
        选择awake后可选 dream_understanding:[{id,expected_version,dream_source,meaning,feeling,objects:[],evidence:[dream_source]}]；引用本轮实际读取的material:dream:...来源。余韵可用正常episodes/foundation/inner/unions承接，参与后续判断和自主选择，不是生成成功就机械加减数值。需要延续到中午或几天，可明确采用联合time_rule的hold/linear/exponential；不统一按两小时归零，保持多久也可以暂不确定。感受可以真实存在，剧情仍是梦；新理解可联系对象，不能编造其现实行为。以后可重新理解同一梦，读到不等于已理解、不自动叠加余波。既有updates/inner/episodes/unions可引用这些实际材料形成变化；人格、关系和稳定认识仍须原采用规则，不因梦直接越过约束。
        dream_understanding可附retention:"active|archive"、retain_until?:未来毫秒或0、review_at?:未来毫秒或0、keywords?:字符串数组。归档或自选保留期到期后退出普通轮换和跨夜取材，关联检索或按ID仍可取回；复查时间不是唤醒预约。先实际查阅梦，再决定整理，不因到期删除原文、已形成感受或认识。
        同一梦可有多种理解。按需附recurrence表达对原梦的选择，auto允许未解感受或持续牵挂带出旧梦，revisit希望重遇，continue希望从已发生的结尾发展，pause暂时搁置，release放下。以后可再读后改变。跨夜仅提供机会，不保证做梦或重现。新梦有自己的编号；醒后cross_night可查旧梦的编号、版本和取材方式，不代表重演了原情节。
        用companion_internal_state get section=rest|dream|dream_understanding|dream_process按id或offset查询；普通请求只选少量日期/关键词索引，不自动带全部梦或全文。醒来后waking_recall自动浮现一段或完整的梦，能直接作为梦的来源。梦因到点、报错或中断未完成时，已生成并保存的片段仍正常浮现，也能写梦醒随记；不补写未生成内容。只解释实际浮现的内容；想起更多时用retrieval按ID与dream_step分页主动回忆。其余索引只供定位。dream_step必须id=参与式dream_process的ID，再用offset分页读取步骤，section=category_versions id=种类:ID回看过程。get section=dream的participatory_processes同时提供参与式梦索引，不会因不在旧梦列表就丢失。参与式梦过程的来源为material:dream_process:...，同样只能作为梦的来源。梦与理解属于私域，不默认表达、写外部记忆或进入群聊。材料未选入本轮不代表遗忘。新记录在轮末报告采用后才供后续请求读取；普通报告不新增调用，无周期造梦。只有该次睡眠已安排梦才运行；无整场十分钟限制，主体主动结束和正常醒来仍生效。报错暂停后约三分钟重试未完成步骤，已完成片段不重放；失败则再等约三分钟。可用companion_life action=dream id=梦境过程ID details:{choice:"resume",note:"续接理由"}手动续梦，choice=end停止续接，旧retry_step仍兼容。仅所属睡眠仍在进行且未到结束时间时续接；旧进程不跨睡眠恢复，也不阻塞新梦。停止原因end_reason及next_retry_at可查询。refused/invalid_response是模型未参与或结果格式不符，不是梦中经历；原始响应保留供核对。只对已生成的环境或主体参与分别形成理解。
    """.trimIndent()
}
