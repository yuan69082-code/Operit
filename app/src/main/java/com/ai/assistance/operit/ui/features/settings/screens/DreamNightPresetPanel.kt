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
import com.ai.assistance.operit.core.companion.DreamRoundDirections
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
    var expanded by remember(role) { mutableStateOf(false) }
    var usePreset by remember(role) { mutableStateOf(false) }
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
    var directions by remember(role) { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var page by remember(role) { mutableIntStateOf(0) }
    var showHelp by remember(role) { mutableStateOf(false) }
    var ready by remember(role) { mutableStateOf(false) }
    var busy by remember(role) { mutableStateOf(false) }
    var error by remember(role) { mutableStateOf("") }
    var refresh by remember(role) { mutableIntStateOf(0) }
    LaunchedEffect(role, refresh) {
        ready = false
        try {
            saved = withContext(Dispatchers.IO) { DreamNightPreset(context).read(role) }
            usePreset = withContext(Dispatchers.IO) { DreamNightPreset(context).isEnabled(role) }
            saved?.let { row ->
                useDate = !row.isNull("night_date")
                date = if (useDate) row.getString("night_date") else DreamNightPreset.tonight().toString()
                forceDream = row.optBoolean("force_dream")
                val selection = row.getJSONObject("selection")
                material = selection.getString("material")
                theme = selection.getString("theme")
                intensity = selection.getString("intensity")
                turns = DreamDesign.presetTurns(selection).toString()
                directions = DreamRoundDirections.read(selection)
                page = 0
                selected = selection.optJSONArray("selected")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
                sourceKinds = selection.optJSONArray("source_kinds")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                    ?: DreamMaterialCatalog.kinds.keys.toSet()
            }
            expanded = usePreset && saved?.let {
                it.optString("status") == "pending" && (!it.has("expires_at") || it.optLong("expires_at") > System.currentTimeMillis())
            } == true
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
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = usePreset, enabled = ready && !busy, onCheckedChange = { enabled ->
                    scope.launch {
                        busy = true
                        try {
                            withContext(Dispatchers.IO) { DreamNightPreset(context).setEnabled(role, enabled) }
                            usePreset = enabled
                            expanded = enabled
                            error = ""
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: "更新预设开关失败" }
                        finally { busy = false }
                    }
                })
                Text("使用预设梦境")
                TextButton(enabled = ready && !busy, onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起" else "展开设置")
                }
            }
            if (!expanded) {
                Text(if (usePreset && saved?.optString("status") == "pending") "已有预定，展开查看详情"
                    else "未启用待用预定时，按原有方式做梦。", style = MaterialTheme.typography.bodySmall)
                if (error.isNotBlank()) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                    TextButton(enabled = !busy, onClick = { refresh++ }) { Text("重新读取") }
                }
                return@Column
            }
            Text(if (usePreset) "开启：使用已保存且待取用的预定；没有待用预定时仍按原机制安排。" else
                "关闭：按原来的主体选择、随机触发等机制安排，预设内容保留但不使用。",
                style = MaterialTheme.typography.bodySmall)
            Text("开关立即保存，只影响之后开始的梦；已经开始或等待续接的梦沿用原安排。", style = MaterialTheme.typography.bodySmall)
            Text("默认等待下一次实际做梦，跨天保留，用一次后结束。每轮安排只交给辅助模型，固定片段作为参考；主体只经历实际场景，自行感受和回应。",
                style = MaterialTheme.typography.bodySmall)
            saved?.let { row ->
                val label = when {
                    row.getString("status") == "used" -> "已取用，参数已固定；梦是否完成请查看梦境记录"
                    row.getString("status") == "cancelled" -> "已取消"
                    row.has("expires_at") && System.currentTimeMillis() >= row.getLong("expires_at") -> "已过期，未延用到下一晚"
                    !usePreset -> "已保存，预设已关闭，暂不使用"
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
                label = { Text("共同背景、人物关系与主线（选填）") },
                placeholder = { Text("主体＝做梦的助手。人物＝梦中的其他角色。例如：女方叫林晚，是主体的伴侣；维修员是初次见面的陌生人。具体节点填写在对应轮次中。") },
                supportingText = { Text("${material.length} / 1200 字 · 每轮只给辅助模型参考；梦中关系不会改写现实关系") },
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
            OutlinedTextField(value = turns, onValueChange = { turns = it; page = 0 }, enabled = ready && !busy,
                label = { Text("梦境次数") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = count == null, supportingText = { Text(if (count == null) "请输入正整数" else "$count 次主体参与，共 ${count.toLong() * 2} 次模型调用") },
                modifier = Modifier.fillMaxWidth())
            Text("每次包括一次场景生成和一次主体回应。主体主动结束、正常醒来或约定的打扰仍可停止；报错后每隔约三分钟自动续接，最多重试两次。不预设时随机短梦3～5次、长梦5～10次。", style = MaterialTheme.typography.bodySmall)
            Text("每轮给辅助模型的安排", style = MaterialTheme.typography.titleSmall)
            Text("一个框对应一轮，辅助模型写到你指定的落点后，交给主体回应。留空或写“自由发挥”都表示顺着已有剧情继续。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { showHelp = !showHelp }) { Text(if (showHelp) "收起填写说明" else "填写说明与示例") }
            if (showHelp) Text("""
                主体＝正在做梦的助手；人物＝梦中的其他角色。首次写清“名字／称谓＋与主体的关系”，之后沿用同一称谓，少用容易混淆的“他／她”。共同人物关系可写在上方背景框。

                用平常说话的方式写即可：本轮必须发生什么 → 经过多久／发生几次 → 如果主体此前做了什么，如何接上 → 写到哪里交给主体。一个节点可以跨几天，不必一天占一轮。

                示例：维修员是陌生人。若主体尚未接受维修，让故障发展到需要立即检修，写出合理经过。随后写维修期间第一、二、三天的关键经历，明确三天过去，写到获准离开维修点为止，再交给主体回应。

                若主体已提前行动，就从已经发生的事实接着写；不要要求撤销他的回应。关键事件由辅助模型在本轮内写完，主体自行体验和回应，不做剧情判分或重写。

                可填写：
                人物及关系：
                本轮必须发生：
                时间经过／发生次数：
                如果主体……，就……：
                可以自由发挥的部分：
                写到……为止，然后交给主体回应。

                “自由发挥”“自己看着弄”等表示顺着剧情自然发展；同一框还有必需节点时，只在其余部分自由发挥。尽量给每轮可完成的安排；主动结束或到点醒来仍然有效。
            """.trimIndent(), style = MaterialTheme.typography.bodySmall)
            if (count != null) {
                // Page the editor so a large custom count cannot allocate thousands of text fields.
                val lastPage = (count - 1) / 10
                val shownPage = page.coerceIn(0, lastPage)
                val first = shownPage * 10 + 1
                val last = minOf(first + 9, count)
                if (count > 10) Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    TextButton(enabled = shownPage > 0, onClick = { page = shownPage - 1 }) { Text("前10轮") }
                    Text("$first～$last / $count 轮", style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = shownPage < lastPage, onClick = { page = shownPage + 1 }) { Text("后10轮") }
                }
                for (round in first..last) key(round) {
                    OutlinedTextField(value = directions[round].orEmpty(), onValueChange = { text ->
                        directions = if (text.isEmpty()) directions - round else directions + (round to text)
                    }, enabled = ready && !busy,
                        label = { Text("第 $round 轮安排（选填）") },
                        placeholder = { Text("主体＝做梦的助手；人物请写名字／称谓及与主体的关系。写清本轮必须发生什么、经过多久、如何承接主体的选择，写到哪里为止。也可写“自由发挥”。") },
                        minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth())
                }
                val hidden = directions.count { (round, text) -> round > count && text.isNotBlank() }
                if (hidden > 0) Text("另有 $hidden 个超出当前次数的框保留了文字，会随预定保存；本次不执行，调大次数可继续编辑。", style = MaterialTheme.typography.bodySmall)
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(enabled = ready && !busy && count != null && material.length <= 1200, onClick = {
                    scope.launch {
                        busy = true
                        try {
                            val night = if (useDate) LocalDate.parse(date.trim()) else null
                            saved = withContext(Dispatchers.IO) {
                                DreamNightPreset(context).save(role, night, material, theme, intensity, "custom",
                                    forceDream = forceDream, selected = selected, sourceKinds = sourceKinds,
                                    expectedId = saved?.takeIf { it.optString("status") == "pending" }?.getString("id"),
                                    interactions = requireNotNull(count), roundDirections = directions.toMap(), enabled = usePreset)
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
