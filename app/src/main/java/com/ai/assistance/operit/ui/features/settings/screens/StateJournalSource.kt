package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun StateJournalSourceDialog(role: String, entry: StateJournalEntry, close: () -> Unit) {
    AutonomySheet("这条记录的依据", onClose = close, scrollKey = entry) {
        Text(entry.title, style = MaterialTheme.typography.titleLarge)
        Text(entry.label + " · " + entry.time, style = MaterialTheme.typography.labelLarge)
        if (entry.value.isNotBlank()) Text(entry.value, style = MaterialTheme.typography.bodyMedium)
        if (entry.text.isNotBlank() && entry.kind != "foundation_change") {
            SelectionContainer { Text(entry.text) }
        }
        StateJournalSources(role, entry.row)
        PrivateFold("技术详情") { SelectionContainer { Text(entry.row.toString(2)) } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StateJournalSources(role: String, row: JSONObject) {
    val references = remember(row) { journalReferences(row) }
    val bindings = journalBindings(row)
    val transition = row.optJSONObject("journal_transition")
    val reason = journalReason(transition ?: row)
    if (reason.isNotBlank()) {
        Text("当时给出的说明", style = MaterialTheme.typography.titleSmall)
        SelectionContainer { Text(reason) }
    }
    val prior = transition?.optJSONObject("before")?.optJSONObject("content") ?: row.optJSONObject("before")
    (prior?.opt("description") as? String)?.takeIf(String::isNotBlank)?.let {
        Text("原来的认识", style = MaterialTheme.typography.titleSmall)
        SelectionContainer { Text(it) }
    }
    if (references.isEmpty()) {
        Text("这条记录没有附上其他原文。", style = MaterialTheme.typography.bodySmall)
        return
    }
    var selected by remember(role, row) { mutableIntStateOf(0) }
    if (references.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        references.forEachIndexed { index, id ->
            FilterChip(selected == index, onClick = { selected = index }, label = {
                Text("${index + 1} · ${journalSourceLabel(bindings?.optJSONObject(id))}")
            })
        }
    }
    val reference = references[selected]
    val binding = bindings?.optJSONObject(reference)
    Text(journalSourceLabel(binding), style = MaterialTheme.typography.titleMedium)
    when {
        binding?.has("visibility_notice") == true -> Text(binding.optString("visibility_notice"))
        binding?.optString("source") == EstablishedContent.ORIGIN -> {
            Text("提交于 " + journalTime(binding.optLong("submitted_at")))
            Text(if (binding.optLong("formed_at") > 0) "填报的形成时间 " + journalTime(binding.optLong("formed_at"))
                else "当时没有填报形成时间。")
            Text("这是已有内容的声明，未核实早期聊天。")
        }
        binding?.optString("source") in setOf("initial_configuration", "legacy_relation") ->
            Text("只保存了当时的设置校验信息，没有原文快照。")
        else -> key(role, row, reference) { StateJournalEvidence(role, reference, binding) }
    }
}

@Composable
private fun StateJournalEvidence(role: String, id: String, binding: JSONObject?) {
    val context = LocalContext.current
    val selected = rememberJournalWindow(role)
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember(selected, retry) { mutableStateOf(false) }
    var source by remember(selected, retry) { mutableStateOf<JSONObject?>(null) }
    var chat by remember(selected, retry) { mutableStateOf("") }
    val material = binding?.optString("source") == "retrieved_material"
    LaunchedEffect(selected, retry) {
        try {
            val result = withContext(Dispatchers.IO) {
                val target = journalWindowForRead(selected, AssistantWindowRouter.chat(context, role))
                val store = InternalStateStore(context)
                require(!store.requireRecipient(role, target))
                val item = if (material) {
                    // The projected binding carries the exact excerpt from that round.
                    // Never look up a newer memory and present it as the old evidence.
                    val snapshot = requireNotNull(binding?.optJSONObject("snapshot"))
                    require(journalMaterialMatches(role, target, id, snapshot))
                    snapshot
                } else {
                    val event = requireNotNull(store.inspectCategory(role, target, "source", id, 0).optJSONObject("item"))
                    if (binding?.has("hash") == true) require(InnerStructure.hash(event) == binding.getString("hash"))
                    PrivateStateView.project(event)
                }
                require(journalSourceMatches(role, id, item) && journalVisibleRow(role, target, item))
                check(AssistantWindowRouter.chat(context, role) == target)
                target to item
            }
            chat = result.first
            source = result.second
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    val evidence = source
    if (failed) {
        Text("没有读到与当时一致的可见原文。原有引用仍在。", color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { retry++ }) { Text("重试") }
        return
    }
    if (evidence == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val memory = material && evidence.optString("type") == "memory_record"
    val prefix = if (memory) "记忆整理于 " else "记录于 "
    Text(prefix + journalTime(evidence.optLong("at")), style = MaterialTheme.typography.labelLarge)
    val text = when {
        material -> evidence.opt("text") as? String
        evidence.has("inner_source") -> evidence.opt("inner_source") as? String
        else -> evidence.opt("detail") as? String
    }
    (evidence.opt("provided_source") as? String)?.takeIf(String::isNotBlank)?.let { Text(it) }
    when {
        text.isNullOrBlank() -> Text("这里只保留了来源说明。")
        text.trimStart().startsWith("{") || text.trimStart().startsWith("[") -> {
            if (evidence.optString("source") == "user_edit") {
                val description = runCatching { JSONObject(text).opt("description") as? String }.getOrNull()
                if (!description.isNullOrBlank()) SelectionContainer { Text(description) }
            }
            PrivateFold("技术详情 · 结构化原文") { SelectionContainer { Text(text) } }
        }
        else -> {
            if (!material && !evidence.has("inner_source")) Text("事件摘录", style = MaterialTheme.typography.labelSmall)
            SelectionContainer { Text(text) }
        }
    }
    if (material) {
        val origin = SubjectOrigins.origin(evidence, role, chat)
        val key = origin?.takeIf { evidence.optJSONObject("locator")?.optString("tool") == "companion_memory" }
            ?.let { JournalKey.fromOrigin(role, it, chat) }
        val reference = if (key == null) origin?.let { PrivateRecordReference.read(role, it) } else null
        var open by remember { mutableStateOf(false) }
        if (key != null || reference != null) {
            TextButton(onClick = { open = true }) { Text(if (key != null) "打开当时那版记忆" else "打开当时的记录") }
            if (open && key != null) JournalOriginal(role, chat, key) { open = false }
            if (open && reference != null) PrivateReferencedRecord(role, chat, reference) { open = false }
        }
    }
}
