package com.ai.assistance.operit.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.MessageReferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The same source-backed quote card works in both assistant message styles. */
@Composable
fun MessageReferenceCard(markup: String, modifier: Modifier = Modifier) {
    val match = remember(markup) { ChatMarkupRegex.replyToTag.find(markup) } ?: return
    val id = remember(markup) { MessageReferences.refId(markup) }
    val context = LocalContext.current
    var expanded by remember(markup) { mutableStateOf(false) }
    var offset by remember(markup) { mutableStateOf(0) }
    val previousOffsets = remember(markup) { mutableStateListOf<Int>() }
    var page by remember(markup) { mutableStateOf<JSONObject?>(null) }
    var error by remember(markup) { mutableStateOf("") }
    LaunchedEffect(id, expanded, offset) {
        if (expanded && id != null) {
            page = null
            error = ""
            try { page = withContext(Dispatchers.IO) { MessageReferences(context).readForDisplay(id, offset) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                error = "原文读取失败：${failure.message}"
                withContext(Dispatchers.IO) {
                    com.ai.assistance.operit.util.BugNotebook.capture(context, "message_reference_ui", "引用原文打开失败", failure)
                }
            }
        }
    }
    OutlinedCard(modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("引用 · ${MessageReferences.unescape(match.groupValues[1])}", style = MaterialTheme.typography.labelLarge)
            SelectionContainer {
                Text(if (expanded && page != null) page!!.getString("text") else MessageReferences.unescape(match.groupValues[3]),
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (error.isNotBlank()) Text(error, style = MaterialTheme.typography.bodySmall)
            if (id != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起原文" else "查看原文") }
                if (expanded) {
                    TextButton(enabled = previousOffsets.isNotEmpty(), onClick = {
                        if (previousOffsets.isNotEmpty()) { offset = previousOffsets.removeAt(previousOffsets.lastIndex); page = null }
                    }) { Text("上一段") }
                    TextButton(enabled = page?.isNull("next_offset") == false, onClick = {
                        page?.takeUnless { it.isNull("next_offset") }?.getInt("next_offset")?.let { next ->
                            previousOffsets.add(offset); offset = next; page = null
                        }
                    }) { Text("下一段") }
                }
            }
        }
    }
}
