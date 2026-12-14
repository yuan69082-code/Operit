package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.DailyMemoryIndex
import com.ai.assistance.operit.core.memory.DailyMemorySettings
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** A group stays on its own library until the user explicitly picks an assistant. */
@Composable
internal fun MemoryBrowser(modifier: Modifier, content: @Composable (String) -> Unit) {
    val context = LocalContext.current
    val manager = remember(context) { CharacterCardManager.getInstance(context) }
    val active by remember(context) { AssistantScope.idFlow(context) }
        .collectAsState(initial = "")
    val pinned by manager.memoryBrowserOwner.collectAsState(initial = null)
    val selected = pinned ?: return
    if (active.isBlank()) return
    val group = AssistantScope.isGroup(active)
    val owner = selected.ifEmpty { active }
    val viewingGroup = AssistantScope.isGroup(owner)
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    fun choose(id: String?) {
        scope.launch {
            try { manager.selectMemoryBrowserOwner(id); error = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "本次选择未保存" }
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                AssistantTargetPicker(owner.takeUnless { viewingGroup }, enabled = true, showExplanation = false) { choose(it) }
            }
            if (selected.isNotEmpty()) TextButton(onClick = { choose(null) }) { Text(if (group) "返回当前群聊" else "跟随当前助手") }
            else if (!viewingGroup) TextButton(onClick = { choose(owner) }) { Text("固定查看") }
        }
        Text(if (viewingGroup) "正在查看群聊记忆库。选择一位助手后，可查看和设置他的个人记忆库。"
             else if (selected.isEmpty()) "选定后会记住查看对象。聊天仍使用各自的记忆库。"
             else "已固定查看这位助手的记忆。不会切换聊天助手。", style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        key(owner) {
            Box(Modifier.fillMaxWidth().weight(1f)) { content(owner) }
        }
    }
}

/** Read-only record browser. A correction is discussed with the assistant using
 * the exact UUID/version; no human edit field silently rewrites its memory. */
@Composable
internal fun DailyMemoryPanel(modifier: Modifier, owner: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val service = remember { DailyMemorySettings(context) }
    val actor = owner
    var name by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var hour by remember { mutableStateOf("1") }
    var query by remember { mutableStateOf("") }
    var order by remember { mutableStateOf("latest") }
    var filter by remember { mutableStateOf("all") }
    var offset by remember { mutableStateOf(0) }
    var page by remember { mutableStateOf<JSONObject?>(null) }
    var detail by remember { mutableStateOf<JSONObject?>(null) }
    var history by remember { mutableStateOf<JSONObject?>(null) }
    suspend fun refresh() {
        val result = withContext(Dispatchers.IO) { service.statistics(actor) to service.preview(actor, query, order, filter, offset) }
        status = result.first; page = result.second
    }
    fun run(block: suspend () -> Unit) {
        scope.launch {
            busy = true; error = null
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { error = e.message?.take(500) ?: "操作未完成，原记录保留" }
            finally { busy = false }
        }
    }
    LaunchedEffect(owner) {
        run {
            detail=null; history=null; page=null; status=null
            name = CharacterCardManager.getInstance(context).getCharacterCard(actor).name
            refresh()
            status?.optJSONObject("config")?.let { hour = it.getInt("hour").toString() }
        }
    }
    // Keep the visible switch in step when the other phone changes it while this page is open.
    val poolRevision by DailyMemorySettings.poolChanges.collectAsState()
    LaunchedEffect(actor, poolRevision) {
        val current = status ?: return@LaunchedEffect
        val updated = withContext(Dispatchers.IO) { DailyMemoryStore(context).config(actor) }
        if (status === current && updated != null) status = JSONObject(current.toString()).put("config", updated)
    }
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name.ifBlank { "当前助手" }, style = MaterialTheme.typography.titleMedium)
        val config = status?.optJSONObject("config")
        val sync = status?.optJSONObject("sync")?.takeUnless { it.optString("state") == "local" }
        if (config != null) {
            val collecting = config.getInt("pool_enabled") == 1
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("今日池自动新增", style = MaterialTheme.typography.titleSmall)
                    Text(if (collecting) "辅助模型会把新内容整理成草稿。关闭后保留已有草稿。"
                        else "已停止新增。已有草稿仍可查阅和整理，重新开启不会补收关闭期间的聊天。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = collecting, enabled = !busy, onCheckedChange = { value ->
                    run { service.setPool(actor, value); refresh() }
                })
            }
            Text("待整理 ${status?.optLong("pool_pending")} 条" +
                (if (config.getInt("enabled") == 0) " · 整理已暂停" else "") +
                (if (sync != null) " · 另一台手机同步后生效" else ""),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (sync != null && actor.isNotBlank()) key(actor) {
            if (config != null) DailyMemoryDeviceControls(actor, name, sync)
            else Text("启用当日记忆库后，可指定负责整理的手机。", style = MaterialTheme.typography.bodySmall)
        }
        if (actor.isNotBlank() && config != null) key(actor) { MemoryTurnButton(actor) }
        Text("每位助手各有自己的库。按下方时间整理已有草稿，关闭今日池自动新增不影响正式记忆和便签。", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(value = hour, onValueChange = { hour = it.take(2) }, label = { Text("当地时间几点后开始整理（0–23）") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && name.isNotEmpty() && status != null, onClick = { run {
                val h = requireNotNull(hour.toIntOrNull()) { "请输入0–23的整数" }
                service.enable(actor, h); refresh()
            } }) { Text(when {
                sync == null -> if (config == null) "启用并接管" else "保存并继续整理"
                config == null -> "启用当日记忆库"
                config.optInt("enabled") == 1 -> "保存时间"
                else -> "恢复整理"
            }) }
            if (config?.optInt("enabled") == 1) OutlinedButton(enabled = !busy, onClick = { run { service.pause(actor); refresh() } }) { Text("暂停整理") }
        }
        DailyMemoryTransferControls(actor) { refresh() }
        Text("启用后旧库停止自动写入，原记录保留待导入。暂停整理仍可查阅，也不会重新开启旧自动入库。辅助模型沿用“功能模型设置 → 记忆”；主模型沿用当前助手。夜间需应用可运行且允许后台自主活动，休息或忙碌时顺延。", style = MaterialTheme.typography.bodySmall)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        status?.let { s ->
            Text("记忆 ${s.getJSONObject("counts").optLong("record")} 条 · 待整理 ${s.optLong("pool_pending")} 条 · 收集受阻 ${s.optLong("collection_blocked")} 批\n" +
                "未确认发布 ${s.optLong("publication_pending")} · 待建索引 ${s.optLong("vector_index_pending")} · 有效互动 ${s.optLong("effective_interaction_days")} 天", style = MaterialTheme.typography.bodySmall)
            fun mb(key: String) = "%.1f".format(s.optLong(key) / 1048576.0)
            Text("原话片段 ${mb("source_bytes")} MiB · 向量 ${mb("vector_bytes")} MiB · 设备可用 ${mb("free_bytes")} MiB\n断联不扣记忆权重。沉底不删除；存储不足时暂停并保留断点。", style = MaterialTheme.typography.bodySmall)
            Text("当前应用堆内存 ${mb("managed_heap_bytes")} MiB · 备份文件 ${mb("archive_files_bytes")} MiB · 共享数据库 ${mb("shared_database_bytes")} MiB\n${s.optString("quantization")}",style=MaterialTheme.typography.bodySmall)
            if(s.optJSONObject("sync")?.optString("state")!="local") Text("原始迁移资料待同步 ${s.optLong("legacy_fragments_waiting_sync")} 片",style=MaterialTheme.typography.bodySmall)
            config?.optString("last_error")?.takeIf { it.isNotBlank() }?.let {
                Text("上次收集未完成 · $it", color = MaterialTheme.colorScheme.error)
            }
        }
        OutlinedTextField(value = query, onValueChange = { query = it.take(200) }, label = { Text("查标题、正文或主题词") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("latest" to "最新记录", "source" to "发生时间", "importance" to "重要程度").forEach { (id, label) ->
                FilterChip(selected = order == id, onClick = { order = id; offset = 0; run { refresh() } }, label = { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("all" to "全部", "protected" to "保护记忆", "cold" to "已沉底").forEach { (id, label) ->
                FilterChip(selected = filter == id, onClick = { filter = id; offset = 0; run { refresh() } }, label = { Text(label) })
            }
            TextButton(enabled = !busy, onClick = { offset = 0; run { refresh() } }) { Text("搜索") }
        }
        val items = page?.optJSONArray("items")
        if (items != null) for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Text(item.getString("title"), style = MaterialTheme.typography.titleSmall)
                    Text("L${item.getInt("layer")} · 重要程度 ${item.getDouble("importance")} · ${if (item.getBoolean("protected")) "保护" else "普通"} · v${item.getInt("version")}", style = MaterialTheme.typography.labelSmall)
                    Text(DateFormat.getDateTimeInstance().format(Date(item.getLong("source_at"))), style = MaterialTheme.typography.labelSmall)
                    Text(item.getString("excerpt"), style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(enabled = !busy, onClick = { run { detail = withContext(Dispatchers.IO) { DailyMemoryIndex(context).detail(actor, item.getString("uuid"), 0) } } }) { Text("详情与来源") }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString("请核对这条记忆：${item.getString("uuid")}，版本${item.getInt("version")}，标题：${item.getString("title")}。我发现的问题是：\n请先用companion_memory get读取原文和来源，再与我讨论纠正；不要把核对当成新经历。"))
                        }) { Text("复制给 AI 核对") }
                    }
                }
            }
        }
        Row {
            TextButton(enabled = !busy && offset > 0, onClick = { offset = (offset - 12).coerceAtLeast(0); run { refresh() } }) { Text("上一页") }
            TextButton(enabled = !busy && page?.isNull("next_offset") == false, onClick = { offset = requireNotNull(page).getInt("next_offset"); run { refresh() } }) { Text("下一页") }
        }
    }
    detail?.let { item -> AlertDialog(onDismissRequest = { detail = null }, title = { Text(item.getString("title")) }, text = {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState())) {
            Text(item.getString("text"))
            Text("主题词：${item.optString("tags")}",style=MaterialTheme.typography.bodySmall)
            Text("关联记录",style=MaterialTheme.typography.titleSmall)
            val links=item.getJSONObject("links"); val relations=links.getJSONArray("items")
            for(i in 0 until relations.length()) { val link=relations.getJSONObject(i)
                Text(link.getString("description"),style=MaterialTheme.typography.bodySmall)
                val target=if(link.getString("source")==item.getString("uuid")) link.getString("target") else link.getString("source")
                TextButton(onClick={run { history=null; detail=withContext(Dispatchers.IO) { DailyMemoryIndex(context).detail(actor,target,0) } }}) { Text("查看关联记忆") }
            }
            if(!links.isNull("next_offset")) TextButton(onClick={run { detail=JSONObject(item.toString()).put("links",withContext(Dispatchers.IO) { DailyMemoryIndex(context).edges(actor,item.getString("uuid"),links.getInt("next_offset")) }) }}) { Text("下一页关联") }
            TextButton(onClick={run { history=withContext(Dispatchers.IO) { com.ai.assistance.operit.data.repository.MemoryRepository(context,DailyMemoryStore(context).profile(actor)).dailyHistory(item.getString("uuid"),0) } }}) { Text("查看历史版本") }
            history?.let { versions ->
                val entries=versions.getJSONArray("items")
                for(i in 0 until entries.length()) { val version=entries.getJSONObject(i); Text("版本 ${version.optInt("version")}：${version.optJSONObject("memory")?.optString("text").orEmpty()}\n${version.optString("reason")}",style=MaterialTheme.typography.bodySmall) }
                if(!versions.isNull("next_offset")) TextButton(onClick={run { history=withContext(Dispatchers.IO) { com.ai.assistance.operit.data.repository.MemoryRepository(context,DailyMemoryStore(context).profile(actor)).dailyHistory(item.getString("uuid"),versions.getInt("next_offset")) } }}) { Text("更早版本") }
            }
            Text("\n原话来源（分页）", style = MaterialTheme.typography.titleSmall)
            val evidence = item.getJSONArray("evidence")
            for (i in 0 until evidence.length()) { val e = evidence.getJSONObject(i); Text("${e.getString("quote")}\n来源 ${e.getString("source")} · 位置 ${e.getInt("start")}\n", style = MaterialTheme.typography.bodySmall) }
            if (!item.isNull("next_offset")) TextButton(onClick = { run { detail = withContext(Dispatchers.IO) { DailyMemoryIndex(context).detail(actor, item.getString("uuid"), item.getInt("next_offset")) } } }) { Text("下一页来源") }
        }
    }, confirmButton = { TextButton(onClick = { detail = null }) { Text("关闭") } }) }
}
