package com.ai.assistance.operit.ui.features.settings.screens

import android.widget.Toast
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.api.chat.enhance.ModelRoutes
import com.ai.assistance.operit.api.chat.enhance.RouteMode
import com.ai.assistance.operit.api.chat.enhance.RouteSetting
import com.ai.assistance.operit.api.chat.enhance.RouteTarget
import com.ai.assistance.operit.api.chat.enhance.RouteUse
import com.ai.assistance.operit.data.model.ModelConfigSummary
import com.ai.assistance.operit.data.model.getModelList
import com.ai.assistance.operit.data.preferences.AssistantScope
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ModelRoutePanel(configs: List<ModelConfigSummary>) {
    val context = LocalContext.current
    val owner by remember(context) { AssistantScope.idFlow(context) }.collectAsState(initial = "")
    if (owner.isBlank()) return
    val routes = remember(owner) { ModelRoutes(context, owner) }
    var expanded by rememberSaveable(owner) { mutableStateOf(false) }
    var use by rememberSaveable(owner) { mutableStateOf(RouteUse.COMMON) }
    var chooseUse by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("API 优先顺序", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "设置") }
            }
            Text("按当前助手保存。网络故障每条最多请求 3 次，失败暂停 10 分钟，到期自动按原顺序使用。",
                style = MaterialTheme.typography.bodySmall)
            if (expanded) {
                Text("启用后，所选服务可能收到该功能的上下文和私密内容。请只添加信任的接口。鉴权、余额或权限错误直接换下一条。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Box {
                    OutlinedButton(onClick = { chooseUse = true }) { Text("${use.label}  ▾") }
                    DropdownMenu(expanded = chooseUse, onDismissRequest = { chooseUse = false }) {
                        RouteUse.values().forEach { item ->
                            DropdownMenuItem(text = { Text(item.label) }, onClick = {
                                use = item
                                chooseUse = false
                            })
                        }
                    }
                }
                key(owner, use) { RouteEditor(routes, use, configs) }
            }
        }
    }
}

@Composable
private fun RouteEditor(routes: ModelRoutes, use: RouteUse, configs: List<ModelConfigSummary>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val options = remember(configs) {
        configs.flatMap { config -> getModelList(config.modelName).map { RouteTarget(config.id, it) } }.distinct()
    }
    var saved by remember { mutableStateOf(routes.read(use)) }
    var edit by remember { mutableStateOf(saved) }
    val inherited = edit.mode == RouteMode.INHERIT
    val targets = if (inherited) routes.order(RouteUse.COMMON) else edit.targets
    val custom = edit.mode == RouteMode.CUSTOM
    var adding by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(targets) {
        now = System.currentTimeMillis()
        while (true) {
            val next = targets.map { routes.until(it) }.filter { it > now }.minOrNull() ?: break
            delay((next - now).coerceAtLeast(1L))
            now = System.currentTimeMillis()
        }
    }
    fun move(target: RouteTarget, delta: Int) {
        val list = edit.targets.toMutableList()
        val at = list.indexOf(target)
        if (at < 0 || at + delta !in list.indices) return
        list.removeAt(at)
        list.add(at + delta, target)
        edit = edit.copy(targets = list)
    }
    fun name(target: RouteTarget): String {
        val config = configs.firstOrNull { it.id == target.configId }
        return "${config?.name ?: "配置已删除"} · ${target.model}"
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        RouteMode.values().filter { it != RouteMode.INHERIT || use != RouteUse.COMMON }.forEach { mode ->
            FilterChip(selected = edit.mode == mode, enabled = !saving,
                onClick = { edit = edit.copy(mode = mode) }, label = { Text(mode.label) })
        }
    }
    if (custom) Text("长按序号拖动或点箭头调整。保存后生效，切换功能前请先保存。",
        style = MaterialTheme.typography.bodySmall)
    else Text(when {
        inherited && targets.isNotEmpty() -> "当前使用通用顺序，可单独指定。"
        use == RouteUse.COMMON -> "跟随通用的功能将使用各自的原配置。"
        use == RouteUse.REPAIR -> "跟随当前实际回复的模型，仅补交状态。"
        else -> "当前使用该功能原有的模型配置。"
    }, style = MaterialTheme.typography.bodySmall)
    if (custom || inherited) targets.forEachIndexed { index, target ->
        key(target) {
            Row(Modifier.fillMaxWidth().height(60.dp), verticalAlignment = Alignment.CenterVertically) {
                val drag = if (!custom || saving) Modifier else Modifier.pointerInput(target) {
                    var offset = 0f
                    val step = 60.dp.toPx()
                    detectDragGesturesAfterLongPress(onDragStart = { offset = 0f }) { change, amount ->
                        change.consume()
                        offset += amount.y
                        while (kotlin.math.abs(offset) >= step) {
                            val delta = if (offset > 0) 1 else -1
                            move(target, delta)
                            offset -= delta * step
                        }
                    }
                }
                Box(drag.width(40.dp).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                    Text("${index + 1} ≡", color = MaterialTheme.colorScheme.primary)
                }
                Column(Modifier.weight(1f)) {
                    Text(name(target), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    val until = routes.until(target)
                    val status = when {
                        target !in options -> "配置已失效，将跳过"
                        until > now -> "暂停至 ${DateFormat.getTimeInstance().format(Date(until))}"
                        else -> null
                    }
                    if (status != null) Text(status, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }
                if (custom) {
                    IconButton(enabled = !saving && index > 0, onClick = { move(target, -1) }) { Text("↑") }
                    IconButton(enabled = !saving && index < targets.lastIndex, onClick = { move(target, 1) }) { Text("↓") }
                    IconButton(enabled = !saving, onClick = { edit = edit.copy(targets = targets - target) }) { Text("×") }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (custom) Box {
            TextButton(enabled = !saving, onClick = { adding = true }) { Text("＋ 添加接口") }
            DropdownMenu(expanded = adding, onDismissRequest = { adding = false }) {
                val available = options.filterNot { it in targets }
                if (available.isEmpty()) DropdownMenuItem(text = { Text("没有可添加的模型，请先管理模型配置") },
                    enabled = false, onClick = {})
                available.forEach { target ->
                    DropdownMenuItem(text = { Text(name(target)) }, onClick = {
                        edit = edit.copy(targets = targets + target)
                        adding = false
                    })
                }
            }
        }
        Spacer(Modifier.weight(1f))
        if (edit != saved) TextButton(enabled = !saving, onClick = { edit = saved }) { Text("取消") }
        Button(enabled = !saving && edit != saved && (!custom || targets.any { it in options }), onClick = {
            saving = true
            val requested = edit
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { routes.save(use, requested) }
                    saved = requested
                    Toast.makeText(context, "已保存${use.label}设置", Toast.LENGTH_SHORT).show()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Toast.makeText(context, "保存失败，请重新检查设置", Toast.LENGTH_SHORT).show()
                } finally {
                    saving = false
                }
            }
        }) { Text(if (edit == saved) "已保存" else "保存") }
    }
}
