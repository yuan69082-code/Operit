package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
    var material by remember(role) { mutableStateOf("") }
    var theme by remember(role) { mutableStateOf("日常") }
    var intensity by remember(role) { mutableStateOf("normal") }
    var rhythm by remember(role) { mutableStateOf("short") }
    var ready by remember(role) { mutableStateOf(false) }
    var busy by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    var refresh by remember(role) { mutableIntStateOf(0) }
    LaunchedEffect(role, refresh) {
        ready = false
        try {
            saved = withContext(Dispatchers.IO) { DreamNightPreset(context).read(role) }
            saved?.let { row ->
                date = row.getString("night_date")
                val selection = row.getJSONObject("selection")
                material = selection.getString("material")
                theme = selection.getString("theme")
                intensity = selection.getString("intensity")
                rhythm = selection.getString("rhythm")
            }
            ready = true
            error = ""
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "读取梦境预定失败" }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("今晚梦境预定", style = MaterialTheme.typography.titleMedium)
            Text("仅影响所选夜晚下一次实际触发的梦，次日中午失效。不会强制入睡或做梦；只向模型提供梦境素材与参数，不附带你的预定操作记录。",
                style = MaterialTheme.typography.bodySmall)
            saved?.let { row ->
                val label = when {
                    row.getString("status") == "used" -> "已取用，本次梦境参数已固定"
                    row.getString("status") == "cancelled" -> "已取消"
                    System.currentTimeMillis() >= row.getLong("expires_at") -> "已过期，未延用到下一晚"
                    else -> "已保存，等待对应夜晚触发"
                }
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
            OutlinedTextField(value = date, onValueChange = { date = it }, enabled = ready && !busy,
                label = { Text("夜晚日期（YYYY-MM-DD）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            TextButton(enabled = ready && !busy, onClick = { date = DreamNightPreset.tonight().toString() }) { Text("选今晚") }
            OutlinedTextField(value = material, onValueChange = { material = it }, enabled = ready && !busy,
                label = { Text("梦境素材") }, placeholder = { Text("例如：夜里的旧书店、窗边的雨声、一本没读完的书") },
                supportingText = { Text("${material.length} / 1200 字 · 原文保留，可在取用前修改") },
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
            Text("长短")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("short" to "短 · 3次", "medium" to "中 · 4次", "long" to "长 · 6次").forEach { (value, label) ->
                    FilterChip(selected = rhythm == value, onClick = { rhythm = value }, enabled = ready && !busy,
                        label = { Text(label) })
                }
            }
            Text("次数指主体参与次数，每次另有一次场景生成。多梦会在主线中间穿插随机侧景，主梦参数保持；主体主动结束、醒来或报错时仍会停止。", style = MaterialTheme.typography.bodySmall)
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(enabled = ready && !busy && material.isNotBlank() && material.length <= 1200, onClick = {
                    scope.launch {
                        busy = true
                        try {
                            val night = LocalDate.parse(date.trim())
                            saved = withContext(Dispatchers.IO) {
                                DreamNightPreset(context).save(role, night, material, theme, intensity, rhythm)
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
