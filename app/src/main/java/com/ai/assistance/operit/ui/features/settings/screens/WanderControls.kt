package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.companion.*
import kotlinx.coroutines.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun WanderControls(role: String, date: LocalDate, zone: ZoneId, changed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(role) { mutableStateOf(false) }
    var feedback by remember(role, date) { mutableStateOf("") }
    var failed by remember(role, date) { mutableStateOf(false) }
    fun book(immediate: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (item, blocked) = withContext(Dispatchers.IO) {
                    val time = PrivateTime(context)
                    check(time.unified(role)) { "请先在自由时间设置里启用时间表" }
                    val blocked = when {
                        !InternalStateStore(context).enabled(role) -> "需启用这位助手的内部状态"
                        com.ai.assistance.operit.core.engine.EngineWindow.associated(context, role) -> "外部引擎关联期间无法本地唤醒"
                        AssistantWindowRouter.chat(context, role).isNullOrBlank() -> "需先进入这位助手的私聊"
                        !AutonomousRuntimeControl(context).allowed() -> "自主运行已暂停或关闭"
                        else -> ""
                    }
                    if (immediate) check(blocked.isEmpty()) { blocked }
                    WanderCalendar(context).schedule(role, date.toString(), immediate) to blocked
                }
                val fmt = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
                fun label(key: String) = fmt.format(Instant.ofEpochMilli(item.getLong(key)))
                feedback = "已安排漫游  ${label("start")} — ${label("end")}" +
                    if (immediate) "，由下一次空闲调度接手" else if (blocked.isNotBlank()) "。$blocked" else ""
                failed = false
                changed()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { failed = true; feedback = e.message ?: "漫游安排未保存" }
            finally { busy = false }
        }
    }
    val today = LocalDate.now(zone)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ book(false) }, Modifier.weight(1f), enabled = !busy && date >= today) { Text("随机漫游") }
        OutlinedButton({ book(true) }, Modifier.weight(1f), enabled = !busy && date == today) { Text("立即漫游") }
    }
    if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall,
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
}

@Composable
private fun RoamSwitch(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun RoamAmount(label: String, text: String, decimal: Boolean = false, onChange: (String) -> Unit) {
    val unlimited = text == "不限"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(value = if (unlimited) "" else text, onValueChange = onChange,
            label = { Text(label) }, modifier = Modifier.weight(1f), singleLine = true,
            enabled = !unlimited, keyboardOptions = KeyboardOptions(
                keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number))
        FilterChip(selected = unlimited, onClick = { onChange(if (unlimited) "" else "不限") }, label = { Text("不限") })
    }
}

@Composable
internal fun WanderSettingsPanel(role: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    PrivateFold("自由漫游与未解念头") {
        var options by remember(role) { mutableStateOf(WanderSettings.read(context, role)) }
        var minutes by remember(role) { mutableStateOf(options.minutes.toString()) }
        var tools by remember(role) { mutableStateOf(if (options.toolLimit == 0) "不限" else options.toolLimit.toString()) }
        var models by remember(role) { mutableStateOf(if (options.modelLimit == 0) "不限" else options.modelLimit.toString()) }
        var fee by remember(role) { mutableStateOf(if (options.dailyCost == 0.0) "不限" else options.dailyCost.toString()) }
        var domains by remember(role) { mutableStateOf(options.hosts.sorted().joinToString("\n")) }
        var limited by remember(role) { mutableStateOf(options.hosts.isNotEmpty()) }
        var result by remember(role) { mutableStateOf("") }
        var saving by remember(role) { mutableStateOf(false) }
        Text("这些权限仅适用于本机当前助手的漫游。保存后生效。", style = MaterialTheme.typography.bodySmall)
        RoamSwitch("允许无目的漫游", options.enabled) { options = options.copy(enabled = it) }
        if (options.enabled) {
            RoamSwitch("允许他自行安排漫游", options.selfSchedule) { options = options.copy(selfSchedule = it) }
            RoamSwitch("允许他延长漫游", options.allowExtend) { options = options.copy(allowExtend = it) }
            RoamSwitch("探索未解念头", options.thoughts) { options = options.copy(thoughts = it) }
            RoamSwitch("允许他主动分享", options.share) { options = options.copy(share = it) }
            OutlinedTextField(minutes, { minutes = it }, label = { Text("默认时长（分钟）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            RoamSwitch("允许联网浏览", options.online) { options = options.copy(online = it) }
            if (options.online) {
                RoamSwitch("只限指定的阅读角来源", limited) { limited = it }
                if (limited) OutlinedTextField(domains, { domains = it }, label = { Text("每行一个完整域名") },
                    placeholder = { Text("example.org") }, modifier = Modifier.fillMaxWidth())
                else Text("可在原有工具授权内自由浏览公开网页。")
            }
            RoamAmount("每场工具次数", tools) { tools = it }
            RoamAmount("每场模型请求次数", models) { models = it }
            RoamAmount("每日模型费用（元）", fee, decimal = true) { fee = it }
            Text("不限次数仍受本场时间和工具权限约束，可能持续产生费用。按本机自然日和本助手的实际用量与配置单价估算，达到金额后停止下一次请求，末笔可能超出。设置金额时缺少价格或用量将停止后续调用。",
                style = MaterialTheme.typography.bodySmall)
        }
        Button(enabled = !saving, onClick = {
            saving = true
            scope.launch {
                try {
                    val next = if (!options.enabled) WanderSettings.read(context, role).copy(enabled = false) else {
                        val hosts = when {
                            !options.online -> WanderSettings.read(context, role).hosts
                            limited -> domains.lines().map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                            else -> emptySet()
                        }
                        require(!options.online || !limited || hosts.isNotEmpty()) { "请填写允许的域名" }
                        options.copy(minutes = requireNotNull(minutes.toIntOrNull()) { "请填写分钟数" },
                            toolLimit = if (tools == "不限") 0 else requireNotNull(tools.toIntOrNull()?.takeIf { it > 0 }) { "请填写工具次数或选不限" },
                            modelLimit = if (models == "不限") 0 else requireNotNull(models.toIntOrNull()?.takeIf { it > 0 }) { "请填写模型次数或选不限" },
                            dailyCost = if (fee == "不限") 0.0 else requireNotNull(fee.toDoubleOrNull()?.takeIf { it > 0 }) { "请填写金额或选不限" }, hosts = hosts)
                    }
                    withContext(Dispatchers.IO) { WanderSettings.save(context, role, next) }
                    options = next
                    limited = next.hosts.isNotEmpty()
                    domains = next.hosts.sorted().joinToString("\n")
                    result = "漫游设置已保存"
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { result = e.message ?: "漫游设置未保存" }
                finally { saving = false }
            }
        }) { Text("保存漫游设置") }
        if (result.isNotEmpty()) Text(result)
    }
}
