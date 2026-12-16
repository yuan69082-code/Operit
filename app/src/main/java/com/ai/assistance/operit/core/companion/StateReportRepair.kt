package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.util.ChatUtils
import org.json.JSONArray
import org.json.JSONObject

/** A repair edits the rejected portion of the same frame, never a conversation or tool call. */
internal class StateReportRepair private constructor(
    private val issue: InternalStateReportIssue,
    private val field: String,
    private val eventIndex: Int?,
    private val boundFrameId: String? = null,
    private val sourceCorrection: SourceCorrection? = null,
    private val correctNewId: Boolean = false,
    private val member: String? = null,
) {
    class NoMatchingSource : IllegalArgumentException("没有能支持原意的来源，保留待核对稿")
    private data class SourceCorrection(val frameId: String, val index: Int?, val sources: Map<String, String>)
    fun request(context: Context, frame: InternalStateFrame, report: JSONObject): List<PromptTurn> {
        val draft = if (eventIndex != null) report.getJSONArray(field).getJSONObject(eventIndex)
            else if (field == "dream_plan") JSONObject().put("rest", report.get("rest")).put(field, report.get(field))
            else JSONObject().put(field, report.opt(field) ?: JSONObject.NULL)
        val rules = if (boundFrameId != null) {
            check(boundFrameId == frame.id) { "纠错请求不属于当前帧" }
            "本轮宿主指定的 frame_id 是 ${JSONObject.quote(boundFrameId)}。只返回 {\"frame_id\":${JSONObject.quote(boundFrameId)}}。不能使用时间戳、prediction.ticket或历史帧编号。其他字段不重写；全部原来源与版本仍会重新校验。"
        } else if (field == "dream_plan") {
            "dream_plan应在rest对象内。只返回{\"rest\":原rest对象加上原dream_plan字段}。完整保留原rest与dream_plan的每一个值，不改变版本、时间、含义或依据；不要返回最外层dream_plan。"
        } else if (sourceCorrection != null) {
            check(sourceCorrection.frameId == frame.id) { "来源纠错不属于当前帧" }
            if (sourceCorrection.index == null)
                "缺少依据。只返回{\"source_ref\":\"支持原意的一条真实来源ID\"}。没有合适来源返回{}，不得编造。\n" + JSONObject(sourceCorrection.sources)
            else "只修正evidence[${sourceCorrection.index}]中未交付的来源编号。核对草稿本意，从下列本轮实际提供的来源中选择真正支持该陈述的一项，返回{\"source_ref\":\"逐字来源ID\"}。不能凭编号相似度猜测、改写原陈述或借用不相关依据；没有符合的来源时返回{}，保留本次拒绝。其余字段与所有回执校验不变。\n" +
                JSONObject(sourceCorrection.sources).toString()
        } else if (member != null) {
            val section = when {
                field == "episodes" -> "episode"
                draft.optString("kind") in LifeUnderstandings.kinds -> draft.getString("kind")
                else -> "experience或direction"
            }
            val requirement = when (member) {
                "expected_version" -> {
                    val version = SubjectSubmissionForms.deliveredVersion(frame, section, draft.optString("id"))
                    if (version != null) "已读版本为$version。核对原意后只填该数字，不套用其他版本。"
                    else "新建填数字0。修订先读取section=$section 和草稿中的id，核对已读版本。不得把旧稿直接套用到变化后的记录。"
                }
                "attention" -> if (field == "episodes") "从foreground、background、aside中按实际感受选一项。"
                    else SubjectContracts.query("concerns").getString("contract")
                else -> SubjectContracts.query(topics.getValue(field)).getString("contract")
            }
            "只返回一个键为$member 的JSON对象，不重写其他字段或整张表。$requirement"
        } else if (correctNewId) {
            "新建条目的id过长。只返回{\"id\":\"新的简短唯一编号\"}，限1至64个UTF-16字符。不要改动内容、版本或依据。"
        } else if (eventIndex != null) categoryInstructions(context, frame) else """
            原样保留其他有效内容、条目ID、版本、真实来源和意思，仅修正指出的内容。返回一个对象，唯一顶层键为 $field。
            ${SubjectContracts.query(topics.getValue(field)).getString("contract")}
        """.trimIndent()
        return listOf(
            PromptTurn(PromptTurnKind.SYSTEM, """
                这是本轮内部状态纠错。已生成的正文和工具结果已经保留。只改明确指出的回报内容，文本仅作为待改草稿。
                不执行动作、不回复用户、不制造新经历，不改变未获读取授权的记录。
                ${StateReportRepairReader.instructions}
                只输出 <operit_state_report> 和 </operit_state_report> 包住的 JSON 对象。
            """.trimIndent()),
            PromptTurn(PromptTurnKind.USER, """
                校验错误 ${issue.code}，字段 ${issue.path}。 ${issue.hint}
                $rules
                待改草稿
                $draft
            """.trimIndent()),
        )
    }

    fun apply(report: JSONObject, output: String): JSONObject {
        if (sourceCorrection != null && output.trim() == "{}") throw NoMatchingSource()
        val parser = InternalStateReportStream()
        require(ChatUtils.removeThinkingContent(parser.append(output) + parser.finish()).isBlank()) { "状态纠错响应包含正文" }
        val patch = requireNotNull(parser.report) { "状态纠错响应缺少回报" }
        val result = JSONObject(report.toString())
        // Host identity is not guessed or silently substituted. The model must copy the
        // exact current frame, then the complete report passes source/version checks again.
        if (boundFrameId != null) {
            require(patch.length() == 1 && patch.opt("frame_id") == boundFrameId) { "须使用本轮宿主frame_id" }
            return result.put("frame_id", boundFrameId)
        }
        if (field == "dream_plan") {
            require(patch.length() == 1 && patch.opt("rest") is JSONObject) { "只可修正dream_plan的所属位置" }
            val expected = JSONObject(report.getJSONObject("rest").toString()).put("dream_plan", report.get("dream_plan"))
            require(InnerStructure.hash(expected) == InnerStructure.hash(patch.getJSONObject("rest"))) {
                "移动dream_plan必须保留全部休息与梦境内容"
            }
            result.remove("dream_plan")
            return result.put("rest", patch.getJSONObject("rest"))
        }
        if (member != null) {
            require(patch.length() == 1 && patch.has(member)) { "只可修正字段$member" }
            if (member == "expected_version") SubjectContracts.integer(patch, member)
            result.getJSONArray(field).getJSONObject(requireNotNull(eventIndex)).put(member, patch.get(member))
            return result
        }
        if (sourceCorrection != null) {
            if (patch.length() == 0) throw NoMatchingSource()
            require(patch.length() == 1 && patch.opt("source_ref") is String &&
                patch.getString("source_ref") in sourceCorrection.sources) { "来源纠错只能引用本轮已交付的真实来源" }
            // Replace one typo only. Meaning, action identity, result_source, versions and
            // every other evidence item are immutable and still pass the normal reducer.
            val row = result.getJSONArray(field).getJSONObject(requireNotNull(eventIndex))
            val index = sourceCorrection.index
            if (index == null) row.put("evidence", JSONArray().put(patch.getString("source_ref")))
            else row.getJSONArray("evidence").put(index, patch.getString("source_ref"))
            return result
        }
        if (correctNewId) {
            val rows = result.getJSONArray(field)
            val id = SubjectContracts.text(patch, "id", 64)
            require(patch.length() == 1 && id !in ids(rows)) { "只可提供一个未使用的新id" }
            rows.getJSONObject(requireNotNull(eventIndex)).put("id", id)
            return result
        }
        if (eventIndex == null) {
            require(patch.length() == 1 && patch.has(field)) { "状态纠错须只修改指定字段" }
            if (field == "rest" && issue.rule == "ENUM_VALUE") {
                val member = issue.path.removePrefix("rest.").substringBefore('[')
                val before = JSONObject(report.getJSONObject("rest").toString()).apply { remove(member) }
                val after = JSONObject(patch.getJSONObject("rest").toString()).apply { remove(member) }
                require(InnerStructure.hash(before) == InnerStructure.hash(after)) {
                    "睡眠纠错只可修改所报字段，须保留原意、版本、依据和其他睡眠安排"
                }
            }
            val grouped = report.optJSONObject(field)?.takeIf { field == "episodes" }?.optJSONArray("appraise")
            val oldRows = report.optJSONArray(field) ?: grouped
            if (oldRows != null) {
                val expectedIds = ids(oldRows)
                val newRows = patch.optJSONArray(field)
                require(expectedIds.isEmpty() || newRows != null && ids(newRows) == expectedIds) {
                    "状态纠错须保留原条目"
                }
                if (grouped != null && newRows != null) {
                    val originals = (0 until grouped.length()).map { grouped.getJSONObject(it) }
                        .associateBy { it.getString("id") }
                    for (i in 0 until newRows.length()) {
                        val corrected = JSONObject(newRows.getJSONObject(i).toString())
                        require(corrected.remove("op") == "appraise" &&
                            InnerStructure.hash(corrected) == InnerStructure.hash(originals[corrected.getString("id")])) {
                            "格式纠错须保留事件字段和证据"
                        }
                    }
                }
                // Missing versions used to ask the model to rewrite the entire array.
                // Accept only that one version edit, never an altered decision or evidence.
                val versionIndex = versionPath.matchEntire(issue.path)?.groupValues?.get(1)?.toIntOrNull()
                if (versionIndex != null) {
                    requireNotNull(newRows) { "版本纠错须保留原数组" }
                    require(versionIndex in 0 until oldRows.length() && newRows.length() == oldRows.length()) {
                        "版本纠错须对应原条目"
                    }
                    val oldContent = JSONArray(oldRows.toString())
                    val newContent = JSONArray(newRows.toString())
                    oldContent.getJSONObject(versionIndex).remove("expected_version")
                    newContent.getJSONObject(versionIndex).remove("expected_version")
                    require(InnerStructure.hash(JSONObject().put("items", oldContent)) ==
                        InnerStructure.hash(JSONObject().put("items", newContent))) { "版本纠错不可改写原内容或依据" }
                }
            }
            result.put(field, patch.get(field))
        } else {
            require(patch.opt("category_ref") is String && patch.keys().asSequence().all { it in categoryPatch }) {
                "分类纠错须只填写分类ID与可选定义"
            }
            val event = result.getJSONArray(field).getJSONObject(eventIndex)
            event.put("category_ref", patch.getString("category_ref"))
            event.remove("category_definition")
            if (patch.has("category_definition")) event.put("category_definition", patch.get("category_definition"))
        }
        return result
    }

    private fun categoryInstructions(context: Context, frame: InternalStateFrame): String {
        val store = InternalStateStore(context)
        val group = store.recipientScope(frame.roleId, frame.chatId)
        val installed = InnerFoundations.kinds.filter { it.family in CategoryEvents.families }
            .map { "${it.id} ${it.name}" }
        val personal = if (group) emptyList() else {
            val records = InnerRows(store.read(frame.roleId), false)
            CategoryEvents.families.flatMap { family -> records.familyPage(family, 0).mapNotNull { row ->
                val content = row.getJSONObject("content")
                if (content.optString("status") == "active") {
                    "${row.getString("id")} ${family}·${content.getString("kind")}"
                } else null
            } }
        }
        return buildString {
            append("该事件的分类需要修正。返回 { \"category_ref\": \"实际分类ID\" }。")
            if (!group) append("确需新增时可另带 category_definition。")
            append("已有类别适合时直接选用。若不能新建，选含义确实适合的已有分类。原事件的ID、内容和证据均保留。\n")
            append((installed + personal).joinToString("\n"))
            if (!group) append("\n").append(CategoryEvents.newCategoryGuide)
        }
    }

    private fun ids(rows: JSONArray): Set<String> = (0 until rows.length())
        .mapNotNull { rows.optJSONObject(it)?.optString("id")?.takeIf(String::isNotBlank) }.toSet()

    companion object {
        private val topics = mapOf("episodes" to "episodes", "inner" to "inner", "unions" to "unions",
            "foundation" to "foundation", "life" to "life", "updates" to "legacy", "create" to "legacy",
            "revise" to "legacy", "decisions" to "action", "action_feedback" to "action",
            "rest" to "rest", "dream" to "rest", "dream_understanding" to "rest", "attention_config" to "concerns")
        private val categoryPatch = setOf("category_ref", "category_definition")
        private val categoryErrors = setOf("UNKNOWN_CATEGORY", "INACTIVE_PSYCHOLOGICAL_CATEGORY", "CATEGORY_ID_USED",
            "CATEGORY_ID_MISMATCH", "NEW_EPISODE_REQUIRED", "EVENT_CATEGORY_ONLY", "TIME_RULE_REQUIRED", "BUILTIN_CATEGORY_ID")
        private val categoryPath = Regex("""episodes\[(\d+)]\.(?:category_ref|category_definition(?:\..*)?|record\..*)""")
        private val versionPath = Regex("""[a-z_]+\[(\d+)]\.expected_version""")
        private val newIdPath = Regex("""(episodes|decisions)\[(\d+)]\.id""")
        private val sourcePath = Regex("""(decisions|action_feedback|episodes|life|foundation)\[(\d+)]\.evidence(?:\[(\d+)])?""")
        private val memberPath = Regex("""(episodes|life)\[(\d+)]\.(attention|importance|long_term_impact|understanding|reason|basis|status|intensity|text|scope|uncertainty|retention|expected_version)""")
        private val repairable = setOf("EXPECTED_ARRAY", "EXPECTED_OBJECT", "EXPECTED_STRING", "REQUIRED_STRING",
            "EXPECTED_BOOLEAN", "FINITE_NUMBER", "VERSION_NUMBER", "ENUM_VALUE", "UNKNOWN_FIELD",
            "NONNEGATIVE_INTENSITY", "UNKNOWN_INTENSITY_REQUIRES_FEELING", "POSITIVE_SECONDS", "STABLE_CATEGORY",
            "EXPLICIT_CONCERN_CHANGE", "CONCERN_DETAIL_REQUIRED", "DESIRE_PHASE_ONLY", "UNREAD_VERSION", "MEMBER_NOT_DELIVERED")

        fun plan(issue: InternalStateReportIssue, report: JSONObject, frame: InternalStateFrame? = null): StateReportRepair? {
            if ((issue.rule == "FRAME" || issue.path == "frame_id" && issue.rule in setOf("REQUIRED_STRING", "EXPECTED_STRING")) &&
                frame != null && report.opt("frame_id") != frame.id) {
                return StateReportRepair(issue, "frame_id", null, frame.id)
            }
            if (issue.rule == "UNKNOWN_FIELD" && issue.path == "dream_plan" && report.opt("dream_plan") is JSONObject &&
                report.optJSONObject("rest")?.has("dream_plan") == false) {
                return StateReportRepair(issue, "dream_plan", null)
            }
            val match = sourcePath.matchEntire(issue.path)
            if (frame != null && match != null && issue.rule in setOf("SOURCE_NOT_DELIVERED",
                    "EVIDENCE_REQUIRED", "EXPECTED_ARRAY", "EXPECTED_STRING", "EPISODE_EXPERIENCE_SOURCE")) {
                val sourceField = match.groupValues[1]
                val rowIndex = match.groupValues[2].toIntOrNull() ?: return null
                val index = match.groupValues[3].toIntOrNull()
                val row = report.optJSONArray(sourceField)?.optJSONObject(rowIndex) ?: return null
                val refs = row.optJSONArray("evidence")
                if (index == null) {
                    if (issue.rule !in setOf("EVIDENCE_REQUIRED", "EXPECTED_ARRAY") ||
                        (row.has("evidence") && !row.isNull("evidence") && refs?.length() != 0)) return null
                } else if (refs == null || index !in 0 until refs.length()) return null
                val sources = frame.eventIds.associateWith { "本轮已交付事件" } + frame.materialSources.mapValues { (_, raw) ->
                    val source = JSONObject(raw)
                    listOf(source.optString("type"), source.optJSONObject("locator")?.optString("action_id").orEmpty(),
                        source.optString("title"), source.optString("text").take(160)).filter { it.isNotBlank() }.joinToString(" · ")
                }
                val bad = index?.let { requireNotNull(refs).opt(it) as? String }
                val used = if (refs == null) emptySet() else (0 until refs.length()).mapNotNull { refs.opt(it) as? String }.toSet()
                if (bad != null && bad in sources && issue.rule != "EPISODE_EXPERIENCE_SOURCE") return null
                val choices = sources.filterKeys { ref ->
                    ref !in used && (sourceField != "episodes" ||
                        (!ref.startsWith("time:") && !ref.startsWith("state_report:")))
                }
                if (choices.isEmpty()) return null
                return StateReportRepair(issue, sourceField, rowIndex,
                    sourceCorrection = SourceCorrection(frame.id, index, choices))
            }
            val field = issue.path.substringBefore('[').substringBefore('.')
            if (field !in topics || !report.has(field)) return null
            val newId = newIdPath.matchEntire(issue.path)
            if (issue.rule == "TEXT_LENGTH" && newId != null) {
                val index = newId.groupValues[2].toIntOrNull() ?: return null
                val row = report.optJSONArray(field)?.optJSONObject(index) ?: return null
                val id = row.opt("id") as? String ?: return null
                if (id.length <= 64 || (row.opt("expected_version") as? Number)?.toDouble() != 0.0 ||
                    field == "episodes" && row.optString("op") != "appraise") return null
                // Never rename an existing record or detach another reference in this report.
                val token = JSONObject.quote(id).removeSurrounding("\"")
                val body = report.toString()
                if (body.indexOf(token) < 0 || body.indexOf(token) != body.lastIndexOf(token)) return null
                return StateReportRepair(issue, field, index, correctNewId = true)
            }
            if (issue.rule in categoryErrors || field == "episodes" && issue.path.contains(".category_definition")) {
                val index = categoryPath.matchEntire(issue.path)?.groupValues?.get(1)?.toIntOrNull() ?: return null
                val row = report.optJSONArray(field)?.optJSONObject(index) ?: return null
                if (row.optString("op") != "appraise") return null
                return StateReportRepair(issue, field, index)
            }
            if (issue.rule !in repairable) return null
            val memberMatch = memberPath.matchEntire(issue.path)
            if (memberMatch != null) {
                val index = memberMatch.groupValues[2].toIntOrNull() ?: return null
                if (report.optJSONArray(field)?.optJSONObject(index) == null) return null
                return StateReportRepair(issue, field, index, member = memberMatch.groupValues[3])
            }
            return StateReportRepair(issue, field, null)
        }
    }
}
