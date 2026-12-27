package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun JournalHeader(name: String, count: Long, pending: Long, active: String, onSelect: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${name.ifBlank { "这位助手" }}的记忆", style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
        Text("正式记忆 $count 篇   ·   待整理 $pending 条", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((id, label) in listOf("all" to "纪念册", "pool" to "今日池", "ledger" to "约定账本", "settings" to "整理与备份")) {
                FilterChip(selected = active == id, onClick = { onSelect(id) }, label = { Text(label) })
            }
        }
    }
}

@Composable
internal fun JournalQuotation(quote: String, limit: Int = Int.MAX_VALUE) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .65f)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("你的原话", color = MaterialTheme.colorScheme.onSecondaryContainer,
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            Text(quote, maxLines = limit, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
internal fun JournalShelf(entries: List<JournalEntry>, onOpen: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        entries.forEachIndexed { index, entry ->
            val special = entry.kind in setOf("commitment", "account")
            Card(onClick = { onOpen(index) }, modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(entry.date, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                        Text(journalKinds[entry.kind] ?: "记忆", style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(entry.title, style = MaterialTheme.typography.titleLarge, maxLines = 3,
                        fontWeight = FontWeight.SemiBold, overflow = TextOverflow.Ellipsis)
                    if (entry.body.isNotBlank() && entry.body != entry.title) {
                        Text(entry.body, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    }
                    if (entry.quote.isNotBlank()) JournalQuotation(entry.quote, 3)
                    val status = listOfNotNull(
                        if (special || entry.state == "uncertain") journalStates[entry.state] else null,
                        if (entry.legacy) "历史迁入" else null, if (entry.archived) "已沉底" else null,
                        if (entry.protected) "受保护" else null
                    ).joinToString(" · ")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.labelMedium)
                            if (entry.recorded.isNotEmpty() && entry.recorded != entry.date)
                                Text("记于 ${entry.recorded}", style = MaterialTheme.typography.labelSmall)
                        }
                        Text("读这篇  ›", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}
