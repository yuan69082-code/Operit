package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Stable, safe diagnostics: neither exception messages nor model-authored field names escape. */
internal class InternalStateReportIssue(
    val stage: String,
    val path: String,
    val rule: String,
    val hint: String = ""
) : IllegalArgumentException("ISR_${rule}: ${path}" + if (hint.isEmpty()) "" else " — $hint") {
    val code: String get() = "ISR_${rule}"
    val summary: String get() = "${code} · ${path} · ${stage}"
    val nextTurnCorrection: String get() = buildString {
        append("上一份状态报告未采用；已成功的工具操作不重做。修正位置：$path。")
        append(when {
            rule == "VERSION_CHANGED" -> "记录已改变。下轮按原id读取当前版本，逐项核对新内容后重新判断。已完成的操作不重复，不能直接把旧稿换成新版本号。"
            hint.isNotBlank() -> hint
            rule == "EXPECTED_ARRAY" -> "该字段须为JSON数组，单项也用[{}]；无变化用[]，不要删掉有意义的原稿。"
            rule == "EXPECTED_OBJECT" -> "该字段须为JSON对象{}，不是数组或字符串。"
            rule in setOf("EXPECTED_STRING", "REQUIRED_STRING") -> "按字段规则提供真实的字符串，必填值不能缺失或为空。"
            rule == "UNKNOWN_CATEGORY" -> "先用companion_internal_state action=get section=episode_repair读取待修稿和现有分类，按真实含义选择或依规则新增子类。"
            rule.contains("VERSION") || rule in setOf("CONFLICT", "REVISION", "FRAME") -> "先读取当前记录、版本和本轮frame_id，再重新评估；禁止覆盖并发更新或沿用旧帧。"
            rule.contains("SOURCE") || rule.contains("EVIDENCE") -> "查事件须用companion_internal_state action=get section=source id=实际事件ID。材料从本轮已交付的编号中选，不能编造或重复计分。"
            rule in setOf("JSON_SHAPE", "TRUNCATED_REPORT", "MISSING_REPORT") -> "最终响应附一份完整的operit_state_report JSON，使用本轮frame_id，保留updates和create数组；可用空数组明确无变化。"
            else -> "用companion_internal_state action=get section=contract查对应字段规则，并读取实际状态后修正；宿主或存储故障不能靠改写内容假装成功。"
        })
        append("下一轮只补仍未成功且仍有效的部分，使用本轮版本和真实来源，不原样重发旧报告。")
    }
}

internal object InternalStateReportDiagnostics {
    const val EPISODES_ARRAY_SHAPE = "\"episodes\":[{\"op\":\"appraise\"}]"

    private val sections = setOf("frame_id", "updates", "create", "revise", "foundation", "inner",
        "episodes", "unions", "decisions", "action_feedback", "rest", "dream", "dream_understanding", "life", "attention_config")
    private val arrays = setOf("updates", "create", "revise", "foundation", "inner", "episodes", "unions", "decisions",
        "action_feedback", "dream_understanding", "life")
    private val objects = setOf("rest", "dream", "attention_config")

    /** Validate only the shared structural protocol. Domain-specific rules remain authoritative. */
    fun validate(report: JSONObject) {
        SubjectContracts.jsonSize(report)
        val unknown = report.keys().asSequence().filter { it !in sections }.toList()
        // Name only this known contract field; arbitrary model-authored keys stay private.
        if (unknown == listOf("dream_plan")) throw InternalStateReportIssue("root", "dream_plan", "UNKNOWN_FIELD",
            "dream_plan须写在rest.dream_plan内，保留原休息与梦境计划，不放在报告最外层。")
        if (unknown.isNotEmpty()) throw InternalStateReportIssue("root", "$", "UNKNOWN_FIELD")
        string(report, "frame_id", "frame_id")
        for (field in arrays) if (field in setOf("updates", "create") || report.has(field)) validateReportArray(report, field)
        for (field in objects) if (report.has(field)) objectField(report, field, field)
    }

    private fun validateReportArray(report: JSONObject, field: String): JSONArray {
        val rows = array(report, field, field)
        for (i in 0 until rows.length()) {
            val path = "$field[$i]"
            val entry = objectAt(rows, i, path)
            when (field) {
                "updates" -> {
                    string(entry, "id", "$path.id")
                    if (entry.has("value")) number(entry, "value", "$path.value")
                    string(entry, "reason", "$path.reason")
                    evidence(entry, path)
                    if (entry.has("unresolved")) boolean(entry, "unresolved", "$path.unresolved")
                }
                "create" -> {
                    objectField(entry, "definition", "$path.definition")
                    string(entry, "reason", "$path.reason")
                    number(entry, "value", "$path.value")
                    evidence(entry, path)
                }
                "revise" -> {
                    string(entry, "id", "$path.id")
                    integer(entry, "expected_version", "$path.expected_version")
                    objectField(entry, "changes", "$path.changes")
                    string(entry, "reason", "$path.reason")
                    evidence(entry, path)
                }
                "foundation" -> {
                    string(entry, "id", "$path.id")
                    integer(entry, "expected_version", "$path.expected_version")
                    // A mapped drive may confirm an inherited custom condition alone.
                    // Its eligibility and original rule are checked by InnerFoundations.
                    if (entry.has("value") || !entry.has("time_conditions")) number(entry, "value", "$path.value")
                    if (entry.has("time_conditions")) objectField(entry, "time_conditions", "$path.time_conditions")
                    array(entry, "evidence", "$path.evidence")
                    evidence(entry, path)
                    if (entry.has("reason")) stringOrEmpty(entry, "reason", "$path.reason")
                    if (entry.has("objects")) stringArray(entry, "objects", "$path.objects")
                    if (entry.has("goals")) stringArray(entry, "goals", "$path.goals")
                }
                "inner" -> {
                    string(entry, "op", "$path.op")
                    string(entry, "id", "$path.id")
                    if (entry.optString("op") == "propose") {
                        objectField(entry, "record", "$path.record")
                        integer(entry, "expected_version", "$path.expected_version")
                        string(entry, "origin", "$path.origin")
                        evidence(entry, path, true)
                    }
                }
                "episodes" -> {
                    string(entry, "op", "$path.op")
                    string(entry, "id", "$path.id")
                    integer(entry, "expected_version", "$path.expected_version")
                    if (entry.optString("op") == "appraise") {
                        string(entry, "category_ref", "$path.category_ref")
                        if (entry.has("category_definition")) objectField(entry, "category_definition", "$path.category_definition")
                        // Explicit unknown is valid for open feelings. The category reducer
                        // checks that null is not used to bypass numeric states in other families.
                        if (!entry.has("intensity") || !entry.isNull("intensity"))
                            number(entry, "intensity", "$path.intensity")
                        stringArray(entry, "evidence", "$path.evidence")
                    }
                }
                "unions" -> {
                    string(entry, "id", "$path.id")
                    integer(entry, "expected_version", "$path.expected_version")
                    array(entry, "members", "$path.members")
                    evidence(entry, path, true)
                }
                "decisions", "action_feedback" -> {
                    string(entry, "id", "$path.id")
                    integer(entry, "expected_version", "$path.expected_version")
                    string(entry, "meaning", "$path.meaning")
                    stringArray(entry, "evidence", "$path.evidence")
                }
                "dream_understanding" -> {
                    string(entry, "id", "$path.id")
                    integer(entry, "expected_version", "$path.expected_version")
                }
            }
        }
        return rows
    }

    // A stale, strictly empty acknowledgement carries no write to rebase. The reducer
    // still rejects that snapshot. Replay conflicts and authored evidence errors never qualify.
    fun skippedEmptyReport(frame: InternalStateFrame, report: JSONObject, failure: Exception): Boolean =
        failure is InternalStateReportRejected && failure.snapshotPath != null &&
            report.length() == 3 && report.opt("frame_id") == frame.id &&
            report.optJSONArray("updates")?.length() == 0 && report.optJSONArray("create")?.length() == 0

    /** Never surface JSONException.message or a user-provided unknown key as a path. */
    fun issue(failure: Exception, stage: String): InternalStateReportIssue = when (failure) {
        is InternalStateReportIssue -> if (failure.stage == "input")
            InternalStateReportIssue(stage, stage + if (failure.path == "$") "" else ".${failure.path}", failure.rule, failure.hint)
            else failure
        is InternalStateReportRejected -> failure.snapshotPath?.let { path ->
            InternalStateReportIssue("snapshot", path, failure.reason.name,
                "宿主保存的版本或事件与本轮快照不一致。已保留原稿，下轮读取最新记录再判断仍需补交的变化，不改编号硬交。")
        } ?: InternalStateReportIssue("contract", failure.reason.name.lowercase(), failure.reason.name)
        is java.io.IOException -> InternalStateReportIssue("storage", stage, "STORAGE",
            "宿主存储失败，保留原稿，存储恢复后再核对。")
        is JSONException -> InternalStateReportIssue(stage, stage, "JSON_SHAPE")
        is IllegalArgumentException -> InternalStateReportIssue(stage, stage, "SEMANTIC_RULE")
        else -> InternalStateReportIssue(stage, stage, "INTERNAL")
    }

    inline fun <T> stage(name: String, body: () -> T): T {
        try { return body() }
        catch (known: InternalStateReportIssue) { throw known }
        catch (known: InternalStateReportRejected) { throw known }
        catch (failure: Exception) {
            if (failure is JSONException || failure is IllegalArgumentException) throw issue(failure, name)
            throw failure
        }
    }

    private fun objectAt(values: JSONArray, index: Int, path: String): JSONObject =
        (values.opt(index) as? JSONObject) ?: throw InternalStateReportIssue("schema", path, "EXPECTED_OBJECT")

    private fun objectField(parent: JSONObject, key: String, path: String): JSONObject =
        (parent.opt(key) as? JSONObject) ?: throw InternalStateReportIssue("schema", path, "EXPECTED_OBJECT")

    /** Validate sections needed by the host before evidence or repair lookup. */
    fun optionalReportArray(report: JSONObject, field: String): JSONArray =
        if (report.has(field)) validateReportArray(report, field) else JSONArray()

    private fun array(parent: JSONObject, key: String, path: String): JSONArray =
        (parent.opt(key) as? JSONArray) ?: throw InternalStateReportIssue("schema", path, "EXPECTED_ARRAY",
            if (path == "episodes") "事件回报用数组，格式 $EPISODES_ARRAY_SHAPE。appraise 写在每条记录的 op 里，再填写事件字段。"
            else "此字段须为 JSON 数组，使用方括号；没有条目时可写空数组。")

    private fun string(parent: JSONObject, key: String, path: String) {
        if (parent.opt(key) !is String || parent.getString(key).isBlank())
            throw InternalStateReportIssue("schema", path, "REQUIRED_STRING")
    }

    private fun stringOrEmpty(parent: JSONObject, key: String, path: String) {
        if (parent.opt(key) !is String)
            throw InternalStateReportIssue("schema", path, "EXPECTED_STRING")
    }

    private fun boolean(parent: JSONObject, key: String, path: String) {
        if (parent.opt(key) !is Boolean)
            throw InternalStateReportIssue("schema", path, "EXPECTED_BOOLEAN")
    }

    private fun number(parent: JSONObject, key: String, path: String) {
        val n = parent.opt(key)
        if (n !is Number || !n.toDouble().isFinite())
            throw InternalStateReportIssue("schema", path, "FINITE_NUMBER")
    }

    private fun integer(parent: JSONObject, key: String, path: String) {
        val n = parent.opt(key)
        if (n !is Number || !n.toDouble().isFinite() || n.toDouble() != n.toInt().toDouble() || n.toInt() < 0)
            throw InternalStateReportIssue("schema", path, "VERSION_NUMBER")
    }

    private fun stringArray(parent: JSONObject, key: String, path: String) {
        val a = array(parent, key, path)
        for (i in 0 until a.length()) {
            if (a.opt(i) !is String) throw InternalStateReportIssue("schema", "$path[$i]", "EXPECTED_STRING")
        }
    }

    private fun evidence(parent: JSONObject, path: String, required: Boolean = false) {
        if (required || parent.has("evidence")) stringArray(parent, "evidence", "$path.evidence")
    }
}
