package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Only projected rows are kept by the UI. The original record, including its version,
 * travels with each preview so that an old entry never opens the latest one by mistake. */
internal data class StateJournalEntry(
    val kind: String,
    val row: JSONObject,
    val title: String,
    val text: String,
    val label: String,
    val at: Long,
    val value: String = "",
    val history: Boolean = false,
) {
    val time: String get() = journalTime(at)
}

internal data class StateJournal(
    val identity: Boolean = false,
    val drives: List<StateJournalEntry> = emptyList(),
    val moods: List<StateJournalEntry> = emptyList(),
    val missing: StateJournalEntry? = null,
    val changes: List<StateJournalEntry> = emptyList(),
    val adopted: List<StateJournalEntry> = emptyList(),
    val proposals: List<StateJournalEntry> = emptyList(),
    val moreAdopted: Boolean = false,
    val moreProposals: Boolean = false,
    val paused: Boolean = false,
)

internal fun journalTime(at: Long): String = if (at <= 0) "时间未留存"
    else SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).format(Date(at))

internal fun journalNumber(raw: Any?, drive: Boolean = false): String {
    val value = (raw as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: return ""
    // Only engine drive values have a [0, 1] contract. Episode intensities can exceed 1.
    if (drive && value <= 1) return if (value > 0 && value < .001) "不足 0.1%"
        else DecimalFormat("0.#").format(value * 100) + "%"
    return if (value > 0 && value < .0001) "不足 0.0001" else DecimalFormat("0.####").format(value)
}

internal fun journalDrive(row: JSONObject) = StateJournalEntry(
    kind = "foundation", row = row, title = row.getString("kind"), text = row.optString("description"),
    label = "驱力", at = row.optLong("updated_at"), value = journalNumber(row.opt("current_value"), true)
)

internal fun journalEpisode(row: JSONObject, title: String, history: Boolean = false): StateJournalEntry {
    val content = row.getJSONObject("content")
    val status = when (content.optString("status")) {
        "resolved" -> "已解决"
        "processing" -> "还在处理"
        "unresolved" -> "尚未解决"
        else -> ""
    }
    val basis = when (content.optString("basis")) {
        "input" -> "本次输入"
        "result" -> "看到结果"
        "recollection" -> "重新想起"
        "reinterpretation" -> "有了新理解"
        else -> "记录感受"
    }
    val then = journalNumber(content.opt("intensity"))
    val now = journalNumber(row.optJSONObject("time_projection")?.opt("intensity"))
    val value = when {
        then.isBlank() -> "强度未量化"
        history || now.isBlank() || now == then -> "当时强度 $then"
        else -> "当时强度 $then · 现在推算 $now"
    }
    return StateJournalEntry("episode", row, title, content.optString("understanding"),
        listOf(basis, status).filter(String::isNotBlank).joinToString(" · "), row.optLong("at"), value, history)
}

internal fun journalChange(row: JSONObject, title: String): StateJournalEntry {
    val content = row.getJSONObject("content")
    val drive = row.optString("parent") == "drive"
    fun amount(item: JSONObject?) = if (item?.opt("formed") == false) "" else journalNumber(item?.opt("value"), drive)
    val after = content.getJSONObject("after")
    val beforeValue = amount(content.optJSONObject("before"))
    val afterValue = amount(after)
    val change = when {
        afterValue.isBlank() -> ""
        beforeValue.isBlank() -> "记为 $afterValue"
        beforeValue == afterValue -> "仍为 $afterValue"
        else -> "$beforeValue → $afterValue"
    }
    return StateJournalEntry("foundation_change", row, title, after.optString("reason"),
        if (drive) "调整驱力" else "调整需要", row.optLong("at"), change, history = true)
}

private val identities = setOf("personality", "self_knowledge", "value", "stance")
internal fun journalIdentity(row: JSONObject, candidate: Boolean): StateJournalEntry? {
    val body = row.optJSONObject(if (candidate) "record" else "content") ?: return null
    if (body.optString("family") !in identities) return null
    if (!candidate && body.optString("status") != "active") return null
    val label = when {
        !candidate -> "已认下"
        body.optString("status") == "retired" -> "提议停用"
        row.has("replaces") || row.optInt("expected_version") > 0 -> "修改候选"
        else -> "尚在考虑"
    }
    return StateJournalEntry(if (candidate) "inner_pending" else "inner", row, body.getString("kind"),
        body.getString("description"), label, row.optLong(if (candidate) "created_at" else "adopted_at"))
}

internal fun journalAdoption(row: JSONObject): StateJournalEntry {
    val body = row.getJSONObject("content")
    val label = when {
        body.optString("status") == "retired" -> "已停用"
        row.optString("source") == "subject_category_registration" -> "为经历新建了类别"
        row.optInt("version") > 1 -> "修改了原来的认识"
        else -> "已认下"
    }
    return StateJournalEntry("inner", row, body.getString("kind"), body.optString("description"),
        label, row.optLong("adopted_at"), history = true)
}

internal fun journalTimeline(entries: List<StateJournalEntry>): List<StateJournalEntry> {
    val unique = entries.distinctBy {
        val id = it.row.optJSONObject("journal_transition")?.optString("id") ?: it.row.optString("id")
        Triple(it.kind, id, it.row.optLong("version"))
    }
    return unique.sortedByDescending { it.at }.map { entry ->
        if (entry.kind != "episode") return@map entry
        val version = entry.row.optInt("previous_version")
        if (version <= 0) return@map entry
        val previous = unique.firstOrNull {
            it.kind == "episode" && it.row.optString("id") == entry.row.optString("id") &&
                it.row.optString("owner") == entry.row.optString("owner") &&
                it.row.optInt("version") == version && it.at <= entry.at
        } ?: return@map entry
        val before = journalNumber(previous.row.optJSONObject("content")?.opt("intensity"))
        val after = journalNumber(entry.row.optJSONObject("content")?.opt("intensity"))
        if (before.isBlank() || after.isBlank() || before == after) entry
        else entry.copy(value = "强度 $before → $after")
    }
}

internal fun journalBindings(row: JSONObject): JSONObject? {
    val body = row.optJSONObject("content") ?: row
    return row.optJSONObject("bindings") ?: row.optJSONObject("evidence") ?: body.optJSONObject("source_bindings") ?: body.optJSONObject("bindings")
        ?: body.optJSONObject("after")?.optJSONObject("source_bindings") ?: row.optJSONObject("source_bindings")
}

internal fun journalReason(row: JSONObject): String {
    val body = row.optJSONObject("content") ?: row
    return listOf(row, body, body.optJSONObject("after")).firstNotNullOfOrNull {
        (it?.opt("reason") as? String)?.takeIf(String::isNotBlank)
    }.orEmpty()
}

internal fun journalTransition(row: JSONObject): StateJournalEntry? {
    val after = row.optJSONObject("after")
    val before = row.optJSONObject("before")
    val then = if (row.optString("operation") == "discarded") before else after
    then ?: return null
    val entry = when (row.optString("operation")) {
        "adopted" -> journalAdoption(then)
        "proposed" -> journalIdentity(then, true)?.copy(label =
            if (then.has("replaces")) "修改了候选" else "提出候选")
        "discarded" -> journalIdentity(then, true)?.copy(label = "撤下候选")
        // A replacement has a superseded and a proposed row. Only show it once.
        else -> null
    } ?: return null
    val family = then.optJSONObject("content")?.optString("family") ?: then.optJSONObject("record")?.optString("family")
    if (family !in identities) return null
    val previous = before?.optJSONObject("content")?.optString("description")
    val text = if (!previous.isNullOrBlank() && previous != entry.text) "原来 $previous\n后来 ${entry.text}" else entry.text
    return entry.copy(at = row.optLong("at"), history = true, text = text,
        row = JSONObject().also { out -> then.keys().forEach { out.put(it, then.get(it)) } }
            .put("journal_transition", row))
}

internal fun journalProjectedForRole(role: String, row: JSONObject): Boolean =
    role.isNotBlank() && row.optString("owner") == role && !row.optBoolean("private_original_omitted") &&
        !row.optBoolean("private_material_omitted") && !row.optBoolean("subject_private_material")

internal fun journalSourceMatches(role: String, reference: String, source: JSONObject): Boolean {
    if (role.isBlank() || reference.isBlank() || source.optString("id") != reference ||
        source.optString("owner", role) != role || source.optString("recipient", role) != role) return false
    return !source.optBoolean("private_original_omitted") && !source.optBoolean("private_material_omitted")
}

internal fun journalMaterialMatches(role: String, chat: String, reference: String, source: JSONObject): Boolean {
    if (chat.isBlank() || !journalSourceMatches(role, reference, source) || source.optString("owner") != role ||
        source.optString("status") != "retrieved" || source.optBoolean("index_only") ||
        source.has("body_read") && !source.optBoolean("body_read")) return false
    val locator = source.optJSONObject("locator") ?: return false
    return listOf(source, locator).all {
        it.optString("owner", role) == role && it.optString("local_chat") in setOf("", chat) &&
            it.optString("chat_id") in setOf("", chat) && !it.optString("parent").startsWith("group:")
    }
}

internal fun journalPageRows(page: JSONObject): List<JSONObject> {
    page.optJSONObject("item")?.let { return listOf(it) }
    val rows = page.optJSONArray("items") ?: page.optJSONArray("records") ?: return emptyList()
    return (0 until rows.length()).map { rows.getJSONObject(it) }
}

internal fun journalWindowForRead(selected: String?, actual: String?): String {
    check(!selected.isNullOrBlank()) { "请先为这位助手建立一个私聊窗口" }
    check(selected == actual) { "私聊窗口已变化，请刷新" }
    return selected
}

internal fun journalVisibleRow(role: String, chat: String, row: JSONObject): Boolean =
    role.isNotBlank() && chat.isNotBlank() && row.optString("owner", role) == role &&
        row.optString("local_chat") in setOf("", chat) &&
        row.optJSONObject("value")?.let { value ->
            value.optString("owner", role) == role && value.optString("local_chat") in setOf("", chat)
        } != false

internal fun journalNext(kind: String, page: JSONObject, offset: Int): Int? {
    val next = page.optInt("next_offset", -1)
    if (next <= offset) return null
    // section=inner shares a cursor with pending proposals. The adopted tab shows only records.
    if (kind == "inner" && page.has("record_count") && page.optLong("record_count") <= next) return null
    return next
}

internal fun journalReferences(row: JSONObject): List<String> {
    val bindings = journalBindings(row)
    val evidence = row.optJSONArray("evidence")
    return buildList {
        bindings?.keys()?.forEach { add(it) }
        if (evidence != null) for (i in 0 until evidence.length()) {
            val item = evidence.get(i)
            if (item is JSONObject) add(item.optString("id")) else if (item is String) add(item)
        }
    }.filter(String::isNotBlank).distinct()
}

internal fun journalSourceLabel(binding: JSONObject?) = when {
    binding?.has("visibility_notice") == true -> "受限的材料"
    else -> when (binding?.optString("source")) {
        "established_import" -> "已有内容声明"
        "user_message" -> "收到的消息"
        "assistant_reply" -> "当时的回复"
        "initial_configuration" -> "初始设置"
        "legacy_relation" -> "原有关系设置"
        "user_edit" -> "用户提交"
        "user_relation_proposal" -> "关系建议"
        "tool_success", "tool_failure" -> "操作结果"
        "retrieved_material" -> when (binding.optString("type")) {
            "memory_record" -> "当时的记忆摘录"
            "saved_chat_excerpt" -> "聊天摘录"
            "actual_operation" -> "当时的操作"
            else -> "当时读到的材料"
        }
        else -> "当时的记录"
    }
}

/** Only schema fields get translated. In particular, text resembling a state
 * name and quoted words in lists retain the author's exact spelling. */
internal fun journalField(field: String, value: Any): String {
    if (value is Boolean) return if (value) "是" else "否"
    val raw = value.toString()
    val choices = when (field) {
        "orientation" -> setOf("like", "dislike", "neutral", "uncertain")
        "horizon" -> setOf("long_term", "short_term", "contextual")
        "ownership" -> setOf("self", "accommodation")
        "level" -> setOf("broad", "specific")
        "attention" -> setOf("foreground", "background", "aside")
        "basis" -> setOf("recollection", "reinterpretation", "input", "result")
        "state" -> setOf("sink", "now", "drop", "resting", "awake", "considering", "chosen", "deferred", "ended",
            "not_formed", "catalogue_available", "base_drive_running", "inherited_rule_running",
            "inherited_rule_retired", "explicitly_formed", "has_real_appraisals")
        "status" -> setOf("active", "retired", "unresolved", "processing", "resolved", "catalogue_available", "ended")
        "execution_status" -> setOf("completed", "failed", "cancelled", "unknown", "started")
        "choice" -> setOf("sink", "now", "drop")
        else -> return raw
    }
    return if (raw in choices) privateValue(raw) else raw
}

internal fun journalEvidenceDates(evidence: JSONObject, material: Boolean, recalledAt: Long?): List<Pair<String, Long>> {
    val at = evidence.optLong("at")
    if (!material || evidence.optString("type") != "memory_record") return listOf("记录" to at)
    val tool = evidence.optJSONObject("locator")?.optString("tool")
    val opened = tool == "companion_memory" && evidence.has("_opened_by")
    val daily = !opened && (evidence.has("recorded_at") || evidence.has("memory_lane"))
    return buildList {
        add("发生" to if (daily) at else evidence.optLong("source_at"))
        add("登记" to evidence.optLong("recorded_at"))
        if (opened) add("查阅" to at)
        if (tool == "get_memory_by_title" && !daily) add("整理更新" to at)
        add("回想" to (recalledAt ?: 0L))
    }
}

internal fun journalEvidenceText(evidence: JSONObject, material: Boolean): String? = when {
    material -> evidence.opt("text") as? String
    evidence.has("inner_source") -> evidence.opt("inner_source") as? String
    else -> evidence.opt("detail") as? String
}

internal fun journalStructuredSource(evidence: JSONObject, text: String): Boolean {
    if (!text.trimStart().startsWith("{") || !text.trimEnd().endsWith("}")) return false
    if (evidence.optString("source") !in setOf("user_edit", "tool_success", "tool_failure") &&
        evidence.optString("type") != "actual_operation") return false
    val body = runCatching { JSONObject(text) }.getOrNull() ?: return false
    if (evidence.optString("source") == "user_edit") return body.has("family") && body.has("kind") && body.has("description")
    return body.has("tool") || body.has("receipt") || body.has("parameters")
}

internal fun journalIntensity(row: JSONObject): Double? {
    val raw = if (row.has("current_value")) row.opt("current_value")
        else row.optJSONObject("content")?.opt("intensity")
    return (raw as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
}

internal fun privateValue(raw: String): String = mapOf("user" to "用户", "like" to "喜欢", "dislike" to "不喜欢", "neutral" to "无感", "uncertain" to "尚不确定",
    "not_formed" to "尚未形成", "catalogue_available" to "基础类别", "base_drive_running" to "按时间变化",
    "inherited_rule_running" to "沿用原有规则", "inherited_rule_retired" to "原规则已停用",
    "explicitly_formed" to "已形成", "has_real_appraisals" to "有具体经历",
    "long_term" to "长期", "short_term" to "短期", "contextual" to "视情境而定", "self" to "自己的偏好", "accommodation" to "为了配合别人",
    "foreground" to "当前关注", "background" to "留在背景", "aside" to "暂放", "unresolved" to "未解决", "processing" to "仍在处理", "resolved" to "已解决，经历仍保留",
    "active" to "持续", "retired" to "已结束，历史保留", "resting" to "正在休息", "awake" to "醒着", "broad" to "广义需要", "specific" to "细分需要",
    "recollection" to "重新想起旧事", "reinterpretation" to "形成了新的理解", "input" to "本次输入", "result" to "实际结果",
    "considering" to "在考虑", "chosen" to "已决定", "deferred" to "暂缓", "ended" to "已结束", "sink" to "先沉着", "now" to "准备表达", "drop" to "主动放下",
    "completed" to "实际完成", "failed" to "失败", "cancelled" to "取消", "unknown" to "结果未知", "started" to "已发起", "true" to "是", "false" to "否")[raw] ?: raw

/** The same visible source drives both the form ID and the submitted evidence. */
internal data class CandidateFormSource(val original: String?, val label: String?) {
    fun identity(row: JSONObject, previous: String): JSONObject =
        JSONObject().put("record", row).put("raw", original ?: JSONObject.NULL)
            // Existing declaration receipts used an empty string for the absent label.
            .put("label", label.orEmpty()).put("previous", previous)
}

internal fun journalFormSource(mode: String, row: JSONObject, original: String, source: String): CandidateFormSource =
    when (mode) {
        "已有确定内容" -> CandidateFormSource(null, null)
        "附原文与来源" -> CandidateFormSource(original, source)
        "提出新的变化" -> CandidateFormSource(row.toString(), "用户在私域提出的完整内容或修订")
        else -> error("请选择候选来源")
    }

internal fun journalImportSummary(total: Long, counts: Map<String, Long>): String {
    val names = mapOf("new" to "新增", "pending" to "已有候选", "withdrawn" to "已撤下",
        "adopted" to "曾采用", "replaced" to "已替换", "closed" to "已结束", "changed" to "待核对")
    return (listOf("已处理 $total 项") + names.mapNotNull { (state, label) ->
        counts[state]?.takeIf { it > 0 }?.let { "$label $it" }
    }).joinToString(" · ")
}
