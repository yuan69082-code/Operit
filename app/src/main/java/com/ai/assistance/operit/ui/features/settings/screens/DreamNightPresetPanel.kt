package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import com.ai.assistance.operit.core.companion.DreamMaterialCatalog
import com.ai.assistance.operit.core.companion.DreamDesign
import com.ai.assistance.operit.core.companion.DreamNightPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalDate

@Composable
internal fun DreamNightPresetPanel(role: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember(role) { mutableStateOf<JSONObject?>(null) }
    var date by remember(role) { mutableStateOf(DreamNightPreset.tonight().toString()) }
    var useDate by remember(role) { mutableStateOf(false) }
    var forceDream by remember(role) { mutableStateOf(false) }
    var sourceKinds by remember(role) { mutableStateOf(DreamMaterialCatalog.kinds.keys.toSet()) }
    var selected by remember(role) { mutableStateOf<List<JSONObject>>(emptyList()) }
    var picker by remember(role) { mutableStateOf(false) }
    var material by remember(role) { mutableStateOf("") }
    var theme by remember(role) { mutableStateOf("日常") }
    var intensity by remember(role) { mutableStateOf("normal") }
    var turns by remember(role) { mutableStateOf("6") }
    var ready by remember(role) { mutableStateOf(false) }
    var busy by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    var refresh by remember(role) { mutableIntStateOf(0) }
    LaunchedEffect(role, refresh) {
        ready = false
        try {
            saved = withContext(Dispatchers.IO) { DreamNightPreset(context).read(role) }
            saved?.let { row ->
                useDate = !row.isNull("night_date")
                date = if (useDate) row.getString("night_date") else DreamNightPreset.tonight().toString()
                forceDream = row.optBoolean("force_dream")
                val selection = row.getJSONObject("selection")
                material = selection.getString("material")
                theme = selection.getString("theme")
                intensity = selection.getString("intensity")
                turns = DreamDesign.presetTurns(selection).toString()
                selected = selection.optJSONArray("selected")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
                sourceKinds = selection.optJSONArray("source_kinds")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                    ?: DreamMaterialCatalog.kinds.keys.toSet()
            }
            ready = true
            error = ""
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "读取梦境预定失败" }
    }
    if (picker) DreamMaterialPicker(role, onDismiss = { picker = false }, onChoose = { row ->
        val next = selected.filterNot { it.getString("id") == row.getString("id") } + row
        if (next.size > 4 || next.sumOf { it.getString("text").length } > 3200) {
            error = "固定素材最多4段、合计3200字，请先移除部分片段"
        } else { selected = next; error = "" }
        picker = false
    })
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("下次梦境预定", style = MaterialTheme.typography.titleMedium)
            Text("默认等待下一次实际做梦，跨天保留，用一次后结束。主线与固定片段只交给辅助模型生成梦境；主体只经历实际场景，自行感受和回应。",
                style = MaterialTheme.typography.bodySmall)
            saved?.let { row ->
                val label = when {
                    row.getString("status") == "used" -> "已取用，参数已固定；梦是否完成请查看梦境记录"
                    row.getString("status") == "cancelled" -> "已取消"
                    row.has("expires_at") && System.currentTimeMillis() >= row.getLong("expires_at") -> "已过期，未延用到下一晚"
                    else -> if (row.optString("timing") == "next") "已保存，等待下次做梦" else "已保存，等待对应夜晚触发"
                }
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = useDate, onCheckedChange = { useDate = it }, enabled = ready && !busy)
                Text("限定夜晚日期（可不选）")
            }
            if (useDate) {
                OutlinedTextField(value = date, onValueChange = { date = it }, enabled = ready && !busy,
                    label = { Text("夜晚日期（YYYY-MM-DD）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("限定日期时，次日中午失效。", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = !forceDream, onClick = { forceDream = false }, enabled = ready && !busy, label = { Text("跟随正常安排") })
                FilterChip(selected = forceDream, onClick = { forceDream = true }, enabled = ready && !busy, label = { Text("必定安排做梦") })
            }
            Text(if (forceDream) "下次入睡安排一次梦；不强制现在入睡。醒来、中断和主体主动结束仍然生效。" else
                "是否做梦仍由原来的随机、主体选择或状态触发决定；未触发时继续等待。", style = MaterialTheme.typography.bodySmall)
            Text("系统抽取哪些区块")
            DreamMaterialCatalog.kinds.entries.chunked(2).forEach { entries ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.forEach { (kind, label) -> FilterChip(selected = kind in sourceKinds,
                        onClick = { sourceKinds = if (kind in sourceKinds) sourceKinds - kind else sourceKinds + kind },
                        enabled = ready && !busy, label = { Text(label) }) }
                }
            }
            Text("从勾选区块的全部保留历史中抽取，包含久远、低权重及已完成的待办。只读取当前助手的资料；未读入的文件正文不参与。", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = ready && !busy, onClick = { picker = true }) { Text("挑选固定原文片段") }
            selected.forEach { row ->
                Column {
                    Text("${DreamMaterialCatalog.kinds[row.getString("kind")]} · ${row.optString("title")}", style = MaterialTheme.typography.labelLarge)
                    Text(row.getString("text"), maxLines = 4, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = ready && !busy, onClick = { selected = selected.filterNot { it.getString("id") == row.getString("id") } }) { Text("移除这一段") }
                }
            }
            OutlinedTextField(value = material, onValueChange = { material = it }, enabled = ready && !busy,
                label = { Text("贯穿整场梦的主线（选填）") }, placeholder = { Text("写下情境、人物关系或持续发展的主线；可以只选资料，不手写") },
                supportingText = { Text("${material.length} / 1200 字 · 主线与固定原文每轮只带给辅助模型，手写部分标为梦境原创素材") },
                isError = material.length > 1200, minLines = 3, maxLines = 7, modifier = Modifier.fillMaxWidth())
            Text("主梦主题")
            DreamDesign.themes.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { value ->
                        FilterChip(selected = theme == value, onClick = { theme = value },
                            enabled = ready && !busy, label = { Text(value) })
                    }
                }
            }
            Text("程度")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("normal" to "正常", "heavy" to "重度").forEach { (value, label) ->
                    FilterChip(selected = intensity == value, onClick = { intensity = value }, enabled = ready && !busy,
                        label = { Text(label) })
                }
            }
            Text("重度表示更鲜明的感官和情绪张力，不强制主体的感受或选择。", style = MaterialTheme.typography.bodySmall)
            val count = turns.toIntOrNull()?.takeIf { it in 1..Int.MAX_VALUE / 2 }
            OutlinedTextField(value = turns, onValueChange = { turns = it }, enabled = ready && !busy,
                label = { Text("梦境次数") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = count == null, supportingText = { Text(if (count == null) "请输入正整数" else "$count 次主体参与，共 ${count.toLong() * 2} 次模型调用") },
                modifier = Modifier.fillMaxWidth())
            Text("每次包括一次场景生成和一次主体回应。主体主动结束、正常醒来或约定的打扰仍可停止；报错约三分钟后在同次睡眠续接。不预设时随机短梦3～5次、长梦5～10次。", style = MaterialTheme.typography.bodySmall)
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(enabled = ready && !busy && count != null && (material.isNotBlank() || selected.isNotEmpty() || sourceKinds.isNotEmpty()) && material.length <= 1200, onClick = {
                    scope.launch {
                        busy = true
                        try {
                            val night = if (useDate) LocalDate.parse(date.trim()) else null
                            saved = withContext(Dispatchers.IO) {
                                DreamNightPreset(context).save(role, night, material, theme, intensity, "custom",
                                    forceDream = forceDream, selected = selected, sourceKinds = sourceKinds,
                                    expectedId = saved?.takeIf { it.optString("status") == "pending" }?.getString("id"), interactions = requireNotNull(count))
                            }
                            error = ""
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: "保存梦境预定失败" }
                        finally { busy = false }
                    }
                }) { Text(if (busy) "保存中…" else "保存预定") }
                TextButton(enabled = ready && !busy && saved?.optString("status") == "pending", onClick = {
                    val id = requireNotNull(saved).getString("id")
                    scope.launch {
                        busy = true
                        try {
                            withContext(Dispatchers.IO) { DreamNightPreset(context).cancel(role, id) }
                            refresh++
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: "取消预定失败" }
                        finally { busy = false }
                    }
                }) { Text("取消预定") }
                TextButton(enabled = !busy, onClick = { refresh++ }) { Text("刷新") }
            }
        }
    }
}
