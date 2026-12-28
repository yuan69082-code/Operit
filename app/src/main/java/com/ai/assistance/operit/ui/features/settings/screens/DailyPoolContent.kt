package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class DailyPoolCard(
    val id: String,
    val day: String,
    val title: String,
    val summary: String,
    val state: String,
    val source: String,
    val reason: String = "",
    val summaryLabel: String = ""
)

/** Long details can be closed at either end, returning to the same card in the outer list. */
@Composable
internal fun DailyPoolJournalContent(
    entries: List<DailyPoolCard>,
    expanded: String? = null,
    onSelect: (String?) -> Unit = {},
    previousPage: (() -> Unit)? = null,
    nextPage: (() -> Unit)? = null,
    details: @Composable (DailyPoolCard) -> Unit = {}
) {
    val selected = entries.indexOfFirst { it.id == expanded }
    val returnTo = remember(entries) { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.forEachIndexed { index, card ->
            if (selected >= 0 && index != selected) return@forEachIndexed
            key(card.id) {
                val open = index == selected
                val anchor = remember { BringIntoViewRequester() }
                val returning = selected < 0 && returnTo.value == card.id
                // A frame callback may still see the single expanded card at the top.
                // Scroll only after the restored siblings have placed this header.
                val placed = remember(open, returning) { mutableStateOf(false) }
                LaunchedEffect(open, returning, placed.value) {
                    if (placed.value && (open || returning)) {
                        anchor.bringIntoView()
                        if (returning) returnTo.value = null
                    }
                }
                val collapse: () -> Unit = {
                    returnTo.value = card.id
                    onSelect(null)
                }
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val summary = listOf(card.summaryLabel, card.summary).filter(String::isNotBlank).joinToString(" · ")
                        Column(
                            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(anchor)
                                .onGloballyPositioned { placed.value = true },
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(listOf(card.day, card.state).filter { it.isNotBlank() }.joinToString(" · "),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Text(card.title, style = MaterialTheme.typography.titleMedium)
                            if (card.source.isNotBlank()) {
                                Text(card.source, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (!open && summary.isNotBlank()) {
                                Text(summary, style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                TextButton(onClick = { if (open) collapse() else onSelect(card.id) }) {
                                    Text(if (open) "收起" else "展开详情")
                                }
                                if (open) {
                                    TextButton(
                                        enabled = index > 0 || previousPage != null,
                                        onClick = { if (index > 0) onSelect(entries[index - 1].id) else previousPage?.invoke() }
                                    ) { Text("上一条") }
                                    TextButton(
                                        enabled = index < entries.lastIndex || nextPage != null,
                                        onClick = { if (index < entries.lastIndex) onSelect(entries[index + 1].id) else nextPage?.invoke() }
                                    ) { Text("下一条") }
                                }
                            }
                        }
                        if (open) {
                            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodyMedium)
                            if (card.reason.isNotBlank()) {
                                Text(card.reason, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            details(card)
                            OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = collapse) {
                                Text("收起并返回列表")
                            }
                        }
                    }
                }
            }
        }
    }
}
