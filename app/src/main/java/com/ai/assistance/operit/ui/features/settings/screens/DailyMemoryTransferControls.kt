package com.ai.assistance.operit.ui.features.settings.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private enum class MemoryDeviceAction { TAKE_OVER, RELEASE }

@Composable
internal fun DailyMemoryDeviceControls(actor: String, name: String, initial: JSONObject) {
    val context = LocalContext.current
    val cloud = remember(context) { DailyMemoryCloud(context) }
    val scope = rememberCoroutineScope()
    var sync by remember(actor) { mutableStateOf(initial) }
    var busy by remember(actor) { mutableStateOf(false) }
    var failure by remember(actor) { mutableStateOf<String?>(null) }

    suspend fun request(action: suspend () -> JSONObject) {
        if (busy) return
        busy = true
        try {
            sync = withContext(Dispatchers.IO) { action() }
            failure = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // A lost reply leaves the outcome unknown. Keep the last confirmed choice.
            failure = e.message?.takeIf { it.isNotBlank() }?.take(300) ?: "未收到服务器确认"
        } finally {
            busy = false
        }
    }

    LaunchedEffect(actor) { request { cloud.refreshOwner(actor) } }
    // The existing sync worker contacts the server. Only read its local snapshot here.
    LaunchedEffect(actor, busy) {
        while (isActive && !busy) {
            delay(3_000)
            try {
                val current = withContext(Dispatchers.IO) { cloud.status(actor) }
                if (!busy) {
                    sync = current
                    if (current.optString("state") in setOf("writer", "reader", "paused", "unassigned") &&
                        current.optString("error").isEmpty()) failure = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failure = e.message?.takeIf { it.isNotBlank() }?.take(300) ?: "无法读取整理设备"
            }
        }
    }

    val state = sync.optString("state")
    if (state == "local") return
    val owner = sync.optString("owner")
    val generation = sync.optLong("generation", -1L)
    val error = failure ?: sync.optString("error")
    val label = when (owner) {
        "this_device" -> "本机"
        "other_device" -> "另一台手机"
        "unassigned" -> "未指定"
        else -> "待确认"
    }
    val stale = error.isNotBlank() || state == "waiting" || state == "connecting"
    // Invalidate an open confirmation if the other device changed the assignment.
    var pending by remember(actor, generation) { mutableStateOf<MemoryDeviceAction?>(null) }
    fun change(action: MemoryDeviceAction) {
        scope.launch {
            request {
                when (action) {
                    MemoryDeviceAction.TAKE_OVER -> cloud.takeover(actor, generation)
                    MemoryDeviceAction.RELEASE -> cloud.release(actor, generation)
                }
            }
        }
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (stale && generation >= 0) "上次指定 · $label" else "整理设备 · $label",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(enabled = !busy, onClick = { scope.launch { request { cloud.refreshOwner(actor) } } }) {
                    Text("刷新")
                }
            }
            Text(when {
                error.isNotBlank() -> error
                state == "connecting" || state == "waiting" -> "正在等待同步确认。"
                generation < 0 -> "请刷新以确认当前整理设备。"
                state == "paused" -> "整理已暂停，设备选择保留。"
                owner == "unassigned" -> "请在负责整理的手机上接手。指定前两台手机都不会整理。"
                owner == "this_device" -> "本机负责整理。接手前已开始的对话请从下一轮继续。"
                else -> "本机可以查阅。只有你确认接手后，整理才会转到本机。"
            }, style = MaterialTheme.typography.bodySmall,
                color = if (error.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
            if (generation >= 0) Row(verticalAlignment = Alignment.CenterVertically) {
                if (owner == "unassigned" || owner == "other_device") {
                    OutlinedButton(enabled = !busy, contentPadding = PaddingValues(horizontal = 12.dp), onClick = {
                        if (owner == "other_device") pending = MemoryDeviceAction.TAKE_OVER
                        else change(MemoryDeviceAction.TAKE_OVER)
                    }) { Text("由本机接手整理") }
                }
                if (owner == "this_device" || owner == "other_device") {
                    TextButton(enabled = !busy, onClick = { pending = MemoryDeviceAction.RELEASE }) { Text("取消指定") }
                }
            }
        }
    }
    pending?.let { action ->
        val release = action == MemoryDeviceAction.RELEASE
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text(if (release) "取消指定整理设备？" else "由本机接手整理？") },
            text = {
                Text(if (release) "取消后，两台手机都会停止整理「$name」的记忆，直到重新指定。已有记忆仍可查阅。"
                    else "「$name」的记忆将改由本机整理，另一台手机会停止整理。选择会一直保留，直到你更改或取消。")
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { pending = null; change(action) }) {
                    Text(if (release) "确认取消指定" else "确认接手")
                }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("返回") } })
    }
}

@Composable
internal fun DailyMemoryTransferControls(actor: String, visible: Boolean = true, changed: suspend () -> Unit) {
    val context=LocalContext.current; val scope=rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }; var password by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("my-ob") }; var reserve by remember { mutableStateOf("128") }
    var token by remember { mutableStateOf("") }; var repository by remember { mutableStateOf("") }; var newRepository by remember { mutableStateOf("operit-memory-backups") }
    var hours by remember { mutableStateOf("24") }; var keep by remember { mutableStateOf("5") }
    var file by remember { mutableStateOf<File?>(null) }; var backup by remember { mutableStateOf<JSONObject?>(null) }
    var revision by remember(actor) { mutableIntStateOf(0) }
    var stagedRestore by remember { mutableStateOf<String?>(null) }
    suspend fun refresh() {
        backup = withContext(Dispatchers.IO) { DailyMemoryBackup(context).state(actor) }
        changed()
    }
    fun run(migrationChanged: Boolean = false, action: suspend () -> Unit = {}) {
        busy = true
        message = ""
        scope.launch {
            try { action(); refresh() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { message = e.message.orEmpty().take(600) }
            finally {
                busy = false
                // An unrelated capacity or backup read must not close a migration the user just opened.
                if (migrationChanged) revision++
            }
        }
    }
    val exportLauncher=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if(uri!=null) run { withContext(Dispatchers.IO) {
            val ready=requireNotNull(file)
            requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { output -> ready.inputStream().use { it.copyTo(output,65536) } }
            message = "已写出加密副本。导出前已回读本机文件并核对清单。目标副本尚未回读，也未执行恢复演练。请另存口令，附件需单独备份。"
        } }
    }
    val restoreLauncher=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            // A failed second selection must never leave the first file as the restore target.
            stagedRestore = null
            run {
                stagedRestore = DailyMemoryBackup(context).stage(actor, uri, password.toCharArray())
                message = "已核对所选文件、清单、原话引用和正式记忆回执。尚未恢复。请确认所属助手，现有记录优先，旧权限和行动不会恢复。"
            }
        }
    }
    val obLauncher=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) run(migrationChanged = true) { DailyMemoryBackup(context).stageOb(actor,uri,source); message="OB 完整清单已验证。请查看批次状态，核对新增和此前迁入的记录。原始材料保存在导出包内。" }
    }
    if (!visible) return
    OutlinedButton(onClick={ expanded=!expanded; if(expanded && !busy && actor.isNotBlank()) run() },enabled=actor.isNotBlank(),modifier=Modifier.fillMaxWidth()) { Text("迁移、备份与处理进度") }
    if(!expanded) return
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("运行状态",style=MaterialTheme.typography.titleSmall)
        OutlinedTextField(value=reserve,onValueChange={reserve=it.take(4)},singleLine=true,label={Text("为聊天和事务预留空间（MiB，32–2048）")})
        TextButton(enabled=!busy,onClick={run { withContext(Dispatchers.IO) { DailyMemoryResources.setReserve(context,requireNotNull(reserve.toIntOrNull())) }; message="预留空间已保存；不清理原记忆。" }}) { Text("保存容量预警设置") }
        Text("迁移旧历史",style=MaterialTheme.typography.titleSmall)
        Text("程序分批搬运，保留原编号、日期和原始字段。迁入不算今天发生，不增加互动天数。旧资料不删除。",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled=!busy,onClick={run(migrationChanged = true) { DailyMemoryTransfer(context).stageLegacy(actor); message="已读取旧本地库。请查看批次状态，核对归属和新增条数。" }}) { Text("读取本助手原本地库") }
        OutlinedTextField(value=source,onValueChange={source=it.take(80)},singleLine=true,label={Text("OB来源实例名（同一库重导保持一致）")})
        OutlinedButton(enabled=!busy,onClick={obLauncher.launch(arrayOf("application/zip","application/octet-stream"))}) { Text("选择OB完整导出包") }
        DailyPoolMigration(
            actor, revision, busy,
            adopt = { id -> run(migrationChanged = true) {
                withContext(Dispatchers.IO) {
                    MemorySpaceClaims.refresh(context)
                    DailyMemoryTransfer(context).adopt(actor, id)
                }
                message = "已确认归入当前助手，后台按断点分批搬运。"
            } },
            pause = { id -> run(migrationChanged = true) {
                withContext(Dispatchers.IO) { DailyMemoryTransfer(context).pause(actor, id) }
            } }
        )
        Text("加密备份与恢复",style=MaterialTheme.typography.titleSmall)
        Text("备份包括原话、正式记忆、历史版本、池和已入库回执；外部附件与向量不包含。仅恢复记忆资料，不恢复权限、登录凭据或执行队列。",style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(value=password,onValueChange={password=it.take(256)},singleLine=true,visualTransformation=PasswordVisualTransformation(),label={Text("备份/恢复口令（至少12字符，另行保管）")})
        Button(enabled=!busy && password.length>=12,onClick={run { file=DailyMemoryBackup(context).export(actor,password.toCharArray()); exportLauncher.launch(requireNotNull(file).name) }}) { Text("验证并导出加密备份") }
        OutlinedButton(enabled=!busy && password.length>=12,onClick={restoreLauncher.launch(arrayOf("application/octet-stream","*/*"))}) { Text("选择旧备份并检查") }
        stagedRestore?.let { id -> OutlinedButton(enabled=!busy,onClick={run(migrationChanged = true) { DailyMemoryBackup(context).restore(actor,id); stagedRestore=null; message="记忆资料恢复完成，原有较新记录保留。语义向量需要按当前模型重建，可能产生模型费用。" }}) { Text("恢复已验证的记忆资料") } }
        OutlinedTextField(value=hours,onValueChange={hours=it.take(3)},label={Text("自动备份间隔（小时，6–168）")},singleLine=true)
        OutlinedTextField(value=keep,onValueChange={keep=it.take(2)},label={Text("保留完整备份份数（2–30）")},singleLine=true)
        Row {
            TextButton(enabled=!busy && password.length>=12,onClick={run { withContext(Dispatchers.IO) { DailyMemoryBackupSchedule(context).configure(actor,password.toCharArray(),requireNotNull(hours.toIntOrNull()),requireNotNull(keep.toIntOrNull())) }; message="自动本机备份已启用；设备丢失仍需设备外副本。" }}) { Text("启用自动备份") }
            TextButton(enabled=!busy,onClick={run { withContext(Dispatchers.IO) { DailyMemoryBackupSchedule(context).disable(actor) }; message="已关闭自动备份，已有副本保留。" }}) { Text("关闭自动备份") }
        }
        backup?.getJSONArray("items")?.let { list ->
            for (i in 0 until minOf(3, list.length())) {
                val row = list.getJSONObject(i)
                key(row.getString("id")) {
                    PoolNote("备份 · ${poolBackupState(row.getString("state"))}")
                    PoolProblem(row.optString("error"))
                    PoolTechnical("备份  ${row.getString("id")} · ${row.getString("state")}")
                }
            }
        }
        Text("GitHub私有副本（自选）",style=MaterialTheme.typography.titleSmall)
        Text("上传的是加密文件；口令和GitHub令牌不放入仓库。需要仓库Contents写入权限；仅创建新库时需要相应建库权限。",style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(value=token,onValueChange={token=it.take(2000)},visualTransformation=PasswordVisualTransformation(),singleLine=true,label={Text("GitHub令牌（仅本次页面使用）")})
        OutlinedTextField(value=repository,onValueChange={repository=it.take(180)},singleLine=true,label={Text("已有私有仓库：用户名/仓库名")})
        OutlinedTextField(value=newRepository,onValueChange={newRepository=it.take(80)},singleLine=true,label={Text("或填写要新建的私有仓库名")})
        TextButton(enabled=!busy && token.isNotBlank(),onClick={run { repository=DailyMemoryBackupRemote(token).createPrivate(newRepository); message="私有备份库已创建：$repository" }}) { Text("创建这个私有备份库") }
        OutlinedButton(enabled=!busy && token.isNotBlank() && repository.isNotBlank() && password.length>=12,onClick={run {
            val current=DailyMemoryBackup(context).export(actor,password.toCharArray()); file=current
            val result=DailyMemoryBackupRemote(token).upload(repository,current,requireNotNull(keep.toIntOrNull()))
            message="远端文件大小和SHA-256已核对：${result.getString("url")}"; token=""
        }}) { Text("生成并上传加密副本") }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(message.isNotBlank()) Text(message,style=MaterialTheme.typography.bodySmall)
    }
}
