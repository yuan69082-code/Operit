package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.CalendarComments
import com.ai.assistance.operit.core.companion.StudyAnnotations
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
internal fun AutonomyPlanAnnotations(role: String, item: JSONObject, onChanged: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val slot = item.getString("id")
    val date = item.getString("_calendar_date")
    val body = item.getString("goal")
    var selection by remember(role, date, slot, body) { mutableStateOf(TextRange.Zero) }
    var notes by remember(role, date, slot) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var offset by remember(role, date, slot) { mutableIntStateOf(0) }
    var more by remember(role, date, slot) { mutableStateOf(false) }
    var target by remember(role, date, slot) { mutableStateOf<JSONObject?>(null) }
    var text by remember(role, date, slot) { mutableStateOf("") }
    var error by remember(role, date, slot) { mutableStateOf("") }
    var busy by remember(role, date, slot) { mutableStateOf(false) }
    LaunchedEffect(role, date, slot, item.optInt("_calendar_version"), offset) {
        try {
            val result = withContext(Dispatchers.IO) { CalendarComments(context).page(role, date, slot, offset) }
            notes = StudyAnnotations.rows(result.getJSONArray("items")); more = !result.isNull("next_offset")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { AppLogger.e("CalendarComments", "读取用户留言失败", failure); error = "留言读取失败，请重新打开便签" }
    }
    val ink = MaterialTheme.colorScheme.secondary
    val transformation = VisualTransformation { source ->
        val annotated = AnnotatedString.Builder(source)
        notes.filter { it.getString("source_text") == body }.forEach {
            annotated.addStyle(SpanStyle(color = ink, textDecoration = TextDecoration.Underline), it.getInt("start"), it.getInt("end"))
        }
        TransformedText(annotated.toAnnotatedString(), OffsetMapping.Identity)
    }
    BasicTextField(value = TextFieldValue(body, selection), onValueChange = { selection = it.selection }, readOnly = true,
        modifier = Modifier.fillMaxWidth(), visualTransformation = transformation,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface))
    Text("长按选中文字，给他的安排划线留言", style = MaterialTheme.typography.labelSmall)
    if (!selection.collapsed) TextButton(enabled = !busy, onClick = {
        val start = minOf(selection.start, selection.end); val end = maxOf(selection.start, selection.end)
        target = JSONObject().put("version", item.getInt("_calendar_version")).put("start", start).put("end", end).put("quote", body.substring(start, end))
        text = ""; error = ""
    }) { Text("给选中文字留言") }
    notes.forEach { note -> key(note.getString("id")) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp)) {
            Text("你留下的批注", style = MaterialTheme.typography.labelMedium, color = ink)
            Text("“${note.getString("quote")}”", style = MaterialTheme.typography.bodySmall)
            Text(note.getString("text"))
            if (note.getString("source_text") != body) Text("对应修改前的安排原文", style = MaterialTheme.typography.labelSmall)
        }
    } }
    if (offset > 0 || more) Row {
        TextButton(enabled = offset > 0, onClick = { offset -= 8 }) { Text("上一页留言") }
        TextButton(enabled = more, onClick = { offset += 8 }) { Text("下一页留言") }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    target?.let { anchor ->
        AlertDialog(onDismissRequest = { if (!busy) target = null }, title = { Text("给这段安排留言") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(anchor.getString("quote"))
                OutlinedTextField(text, { text = it }, label = { Text("你的留言") }, enabled = !busy)
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            } }, confirmButton = { TextButton(enabled = !busy && text.isNotBlank() && text.length <= 2000, onClick = {
                busy = true; error = ""
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { CalendarComments(context).add(role, date, slot, anchor.getInt("version"),
                            anchor.getInt("start"), anchor.getInt("end"), anchor.getString("quote"), text) }
                        target = null; offset = 0; selection = TextRange.Zero; onChanged()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { AppLogger.e("CalendarComments", "用户留言未保存", failure); error = failure.message.orEmpty() }
                    finally { busy = false }
                }
            }) { Text("保存留言") } }, dismissButton = { TextButton(enabled = !busy, onClick = { target = null }) { Text("返回") } })
    }
}
