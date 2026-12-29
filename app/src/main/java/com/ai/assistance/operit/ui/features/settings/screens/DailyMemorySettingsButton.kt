package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.DailyMemorySettings
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.ZoneId
import androidx.compose.runtime.saveable.rememberSaveable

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
    key(owner) { OwnerJournal(modifier, owner) }
}

@Composable
private fun OwnerJournal(modifier: Modifier, owner: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = remember { DailyMemorySettings(context) }
    val actor = owner
    var name by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<JSONObject?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var hour by remember { mutableStateOf("1") }
    var destination by rememberSaveable { mutableStateOf("all") }
    var revision by remember { mutableIntStateOf(0) }
    var request by remember { mutableIntStateOf(0) }
    suspend fun refresh() {
        val ticket = ++request
        val result = withContext(Dispatchers.IO) { service.overview(actor) }
        if (request == ticket) {
            status = result
            revision++
        }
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
    val scroll = rememberScrollState()
    Column(modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let {
            Text("操作还没有完成。", color = MaterialTheme.colorScheme.error)
            PrivateFold("查看原因") { Text(it) }
        }
        val current = status
        if (current == null) {
            if (!busy && error != null) TextButton(onClick = { run {
                name = CharacterCardManager.getInstance(context).getCharacterCard(actor).name
                refresh()
                status?.optJSONObject("config")?.let { hour = it.getInt("hour").toString() }
            } }) { Text("重新读取") }
            return@Column
        }
        val config = current.optJSONObject("config")
        val sync = current.optJSONObject("sync")?.takeUnless { it.optString("state") == "local" }
        val section = if (config == null) "settings" else destination
        val settings = section == "settings"
        if (config == null) Text("${name}的当日记忆库", style = MaterialTheme.typography.titleLarge)
        else {
            JournalHeader(name, current.getLong("published"), current.getLong("pool_pending"), section) {
                if (section == it && !busy) run { refresh() }
                destination = it
                scope.launch { scroll.scrollTo(0) }
            }
            if (section == "all") MemoryTurnButton(actor)
            if (current.optLong("collection_blocked") > 0 || config.optString("last_error").isNotBlank())
                Text("有内容还没收集完成。请到今日池的整理异常里查看。", color = MaterialTheme.colorScheme.error)
            if (current.optLong("publication_pending") > 0)
                Text("还有 ${current.optLong("publication_pending")} 项尚未确认发布。", style = MaterialTheme.typography.bodySmall)
            if (section == "all" || section == "ledger") key(actor, section) {
                JournalCollection(actor, service, section, ZoneId.of(config.getString("zone")), revision) {
                    scope.launch { scroll.scrollTo(0) }
                }
            }
        }
        if (config != null && (section == "pool" || settings)) {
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
        if (section == "pool") DailyPoolBrowser(actor)
        if (settings) {
            if (sync != null && actor.isNotBlank()) key(actor) {
                if (config != null) DailyMemoryDeviceControls(actor, name, sync)
                else Text("启用当日记忆库后，可指定负责整理的手机。", style = MaterialTheme.typography.bodySmall)
            }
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
        }
        DailyMemoryTransferControls(actor, visible = settings) { refresh() }
        if (settings) {
            Text("启用后旧库停止自动写入，原记录保留待导入。暂停整理仍可查阅，也不会重新开启旧自动入库。辅助模型沿用“功能模型设置 → 记忆”；主模型沿用当前助手。夜间需应用可运行且允许后台自主活动，休息或忙碌时顺延。", style = MaterialTheme.typography.bodySmall)
            PrivateFold("整理进度与存储详情") {
                MemoryStorage(actor, service, revision)
            }
        }
    }
}

@Composable
private fun MemoryStorage(actor: String, service: DailyMemorySettings, revision: Int) {
    key(actor, revision) {
        var status by remember { mutableStateOf<JSONObject?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try { status = withContext(Dispatchers.IO) { service.statistics(actor) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
        }
        if (failed) Text("存储详情暂时不可用，请收起后重试。")
        else if (status == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        val config = status?.optJSONObject("config")
        val s = status
        if (s != null) {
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
    }
}
