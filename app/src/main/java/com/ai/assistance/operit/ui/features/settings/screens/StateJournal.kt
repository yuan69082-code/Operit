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
