package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Stateless archive navigation. Choosing a chip only switches the piece being read. */
@Composable
internal fun StateJournalBoard(
    state: StateJournal,
    onOpen: (StateJournalEntry) -> Unit,
    onSource: (StateJournalEntry) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.identity) {
            Text("性格与自我认识", style = MaterialTheme.typography.titleLarge)
            Text("已认下的心里话", style = MaterialTheme.typography.titleMedium)
            if (state.adopted.isEmpty()) Caption("还没有采用的人格、自我认识、价值或立场。")
            else JournalChips(state.adopted, onOpen, onSource)
            if (state.moreAdopted) Caption("这里只列出一页，下面可按类别查阅全部内容。")
            HorizontalDivider()
            Text("候选 · 还没认下", style = MaterialTheme.typography.titleMedium)
            if (state.proposals.isNotEmpty()) JournalChips(state.proposals, onOpen, onSource)
            else Caption(if (state.moreProposals) "这页候选中没有关于性格与自我的内容。" else "暂时没有这类候选。")
            if (state.moreProposals) Caption("还有其他候选，可在“全部候选与修订”中翻页。")
        } else {
            Text("此刻的心绪", style = MaterialTheme.typography.titleLarge)
            if (state.paused) Caption("本机内部状态已关闭，下面保留已有记录和暂停时的值。")
            val scale = (state.moods + listOfNotNull(state.missing)).mapNotNull { journalIntensity(it.row) }
                .maxOrNull()?.takeIf { it > 0.0 }
            if (scale != null) Caption("心绪刻度从 0 到本页最高记录值 ${journalNumber(scale)}，只比较当时的强度。")
            if (state.moods.isEmpty()) Caption("基础情绪和第一页个人情绪里，暂未查到可见的经历。")
            else {
                Caption("每种情绪显示最近记录的一件事。个人分类先看第一页。")
                JournalChips(state.moods, onOpen, onSource, scale)
            }
            state.missing?.let { JournalExcerpt(it, onOpen, onSource, scale) }
                ?: Caption("思念 · 暂未查到可见的经历。")
            Text("驱力", style = MaterialTheme.typography.titleMedium)
            DriveGrid(state.drives, onOpen)
            Caption("点开驱力可看含义、变化和相关经历。")
        }
        if (state.changes.isNotEmpty()) {
            HorizontalDivider()
            Text("最近的变化", style = MaterialTheme.typography.titleMedium)
            Caption("从最近一批存档按时间排列。每条记录都可以回看当时的内容。")
            var all by remember(state) { mutableStateOf(false) }
            val rows = if (all) state.changes else state.changes.take(3)
            rows.forEach { entry ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(5.dp))
                        Surface(
                            shape = MaterialTheme.shapes.extraLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(10.dp),
                        ) {}
                        VerticalDivider(Modifier.height(46.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Caption(entry.time)
                        Text(listOf(entry.title, entry.label).filter(String::isNotBlank).joinToString(" · "),
                            style = MaterialTheme.typography.titleSmall)
                        if (entry.value.isNotEmpty()) Caption(entry.value)
                        if (entry.text.isNotBlank()) Text(entry.text, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        JournalActions(entry, onOpen, onSource)
                    }
                }
            }
            if (state.changes.size > 3) TextButton(onClick = { all = !all }) {
                Text(if (all) "收起" else "展开本批另外 ${state.changes.size - 3} 条")
            }
        } else Caption("最近一批存档里没有这类变化。更早的经历可以在各条记录中查找。")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalChips(entries: List<StateJournalEntry>, onOpen: (StateJournalEntry) -> Unit,
                         onSource: (StateJournalEntry) -> Unit, scale: Double? = null) {
    var selected by remember(entries) { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (entries.size > 1 || entries.first().kind != "episode") FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            entries.forEachIndexed { index, entry ->
                FilterChip(selected == index, onClick = {
                    if (selected == index) onOpen(entry) else selected = index
                }, label = {
                    Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                })
            }
        }
        JournalExcerpt(entries[selected], onOpen, onSource, scale)
    }
}

@Composable
private fun JournalExcerpt(entry: StateJournalEntry, onOpen: (StateJournalEntry) -> Unit,
                           onSource: (StateJournalEntry) -> Unit, scale: Double? = null) {
    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = if (entry.kind == "inner_pending") MaterialTheme.colorScheme.surfaceVariant
            else MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(entry.title + " · " + entry.label, style = MaterialTheme.typography.titleSmall)
            Text(entry.text, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (scale != null) journalIntensity(entry.row)?.let { Thermometer(it / scale, Modifier.fillMaxWidth()) }
            Text(listOf(entry.time, entry.value).filter(String::isNotBlank).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall)
            JournalActions(entry, onOpen, onSource)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalActions(entry: StateJournalEntry, onOpen: (StateJournalEntry) -> Unit,
                           onSource: (StateJournalEntry) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { onOpen(entry) }) { Text(if (entry.history) "看当时" else "看全文") }
        TextButton(onClick = { onSource(entry) }) { Text("看依据") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DriveGrid(drives: List<StateJournalEntry>, onOpen: (StateJournalEntry) -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        drives.forEach { entry ->
            OutlinedCard(onClick = { onOpen(entry) }, modifier = Modifier.widthIn(min = 80.dp)) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Text(entry.title, style = MaterialTheme.typography.labelLarge)
                    Text(entry.value.ifEmpty { "未量化" }, style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary)
                    journalIntensity(entry.row)?.takeIf { it <= 1.0 }?.let { Thermometer(it, Modifier.width(60.dp)) }
                }
            }
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

// The neighbouring label exposes the exact number to accessibility services. No
// extra slider semantics: this is an observation, never an editable control.
@Composable
private fun Thermometer(fraction: Double, modifier: Modifier) {
    val ink = MaterialTheme.colorScheme.primary
    Canvas(modifier.height(18.dp)) {
        val r = 5.dp.toPx()
        val x = (size.width - 2 * r).coerceAtLeast(0f)
        val start = Offset(r, center.y)
        val end = Offset(r + x, center.y)
        val point = Offset(r + x * fraction.toFloat(), center.y)
        drawLine(ink.copy(alpha = .18f), start, end, 6.dp.toPx(), StrokeCap.Round)
        drawCircle(ink.copy(alpha = .18f), r, start)
        if (fraction > 0) {
            drawLine(ink, start, point, 6.dp.toPx(), StrokeCap.Round)
            drawCircle(ink, r, start)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun JournalFold(title: String, body: @Composable ColumnScope.() -> Unit) {
    var open by remember(title) { mutableStateOf(false) }
    var returnToTitle by remember(title) { mutableStateOf(false) }
    val anchor = remember(title) { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    OutlinedCard(Modifier.fillMaxWidth().onGloballyPositioned {
        // Request the title only after the collapsed card and parent scroll bounds
        // have been placed. An animation from the old position can overshoot it.
        if (!open && returnToTitle) {
            returnToTitle = false
            scope.launch { anchor.bringIntoView() }
        }
    }) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            TextButton(onClick = { open = !open }, modifier = Modifier.bringIntoViewRequester(anchor)
                .semantics { stateDescription = if (open) "已展开" else "已收起" }) {
                Text((if (open) "▾ " else "▸ ") + title)
            }
            if (open) {
                body()
                TextButton(onClick = { open = false; returnToTitle = true }) { Text("收起 · $title") }
            }
        }
    }
}

@Composable
internal fun StateJournalExcerptEvidence(evidence: JSONObject, material: Boolean, recalledAt: Long?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        journalEvidenceDates(evidence, material, recalledAt).forEach { (label, at) ->
            Text("$label · ${journalTime(at)}", style = MaterialTheme.typography.labelLarge)
        }
        (evidence.opt("provided_source") as? String)?.takeIf(String::isNotBlank)?.let { Text(it) }
        val text = journalEvidenceText(evidence, material)
        when {
            text.isNullOrBlank() -> Text("这里只保留了来源说明。")
            journalStructuredSource(evidence, text) -> {
                if (evidence.optString("source") == "user_edit") {
                    val description = JSONObject(text).opt("description") as? String
                    if (!description.isNullOrBlank()) SelectionContainer { Text(description) }
                }
                JournalFold("技术详情 · 结构化原文") { SelectionContainer { Text(text) } }
            }
            else -> {
                if (!material && !evidence.has("inner_source")) Caption("事件摘录")
                SelectionContainer { Text(text) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StateCandidateReceipt(
    receipt: JSONObject,
    enabled: Boolean,
    onProposeAgain: () -> Unit,
    onDismiss: () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(receipt.getString("notice"), style = MaterialTheme.typography.titleSmall)
            if (receipt.optBoolean("can_propose_again")) {
                Text("重新提出会另存一份候选，原提交保留在历史里。助手仍可自行决定是否采用。",
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(enabled = enabled, onClick = onProposeAgain) { Text("作为新候选提出") }
                    TextButton(enabled = enabled, onClick = onDismiss) { Text("返回修改") }
                }
            }
        }
    }
}
