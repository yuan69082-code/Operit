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
internal fun DailyMemoryTransferControls(actor: String, changed: suspend () -> Unit) {
    val context=LocalContext.current; val scope=rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }; var password by remember { mutableStateOf("") }
    var source by remember { mutableStateOf("my-ob") }; var reserve by remember { mutableStateOf("128") }
    var token by remember { mutableStateOf("") }; var repository by remember { mutableStateOf("") }; var newRepository by remember { mutableStateOf("operit-memory-backups") }
    var hours by remember { mutableStateOf("24") }; var keep by remember { mutableStateOf("5") }
    var file by remember { mutableStateOf<File?>(null) }; var backup by remember { mutableStateOf<JSONObject?>(null) }
    var imports by remember { mutableStateOf<JSONObject?>(null) }
    var pool by remember { mutableStateOf<JSONObject?>(null) }; var poolOffset by remember { mutableStateOf(0) }
    var stagedRestore by remember { mutableStateOf<String?>(null) }
    var threads by remember(actor) { mutableStateOf<JSONObject?>(null) }
    var thread by remember(actor) { mutableStateOf<JSONObject?>(null) }
    var importItems by remember(actor) { mutableStateOf<JSONObject?>(null) }
    var importJob by remember(actor) { mutableStateOf("") }
    var raw by remember(actor) { mutableStateOf<JSONObject?>(null) }
    var rawId by remember(actor) { mutableStateOf("") }
    suspend fun refresh() { withContext(Dispatchers.IO) {
        imports=DailyMemoryTransfer(context).status(actor); backup=DailyMemoryBackup(context).state(actor)
    }; changed() }
    fun run(action: suspend () -> Unit) { scope.launch {
        busy=true; message=""
        try { action(); refresh() }
        catch(cancelled: CancellationException) { throw cancelled }
        catch(e: Exception) { message=e.message.orEmpty().take(600) }
        finally { busy=false }
    } }
    val exportLauncher=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if(uri!=null) run { withContext(Dispatchers.IO) {
            val ready=requireNotNull(file)
            requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { output -> ready.inputStream().use { it.copyTo(output,65536) } }
            message="已写出加密副本。本机恢复演练已通过；请把口令另存，附件需要单独备份。"
        } }
    }
    val restoreLauncher=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) run { stagedRestore=DailyMemoryBackup(context).stage(actor,uri,password.toCharArray()); message="文件、清单和原话引用已验证。确认所属助手后可恢复；当前记录优先，旧权限和行动不会恢复。" }
    }
    val obLauncher=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) run { DailyMemoryBackup(context).stageOb(actor,uri,source); message="OB完整清单已验证，历史资料放入待确认批次。I/You等原始材料保存在导出包内，不覆盖现有人格关系。" }
    }
    OutlinedButton(onClick={ expanded=!expanded; if(expanded && actor.isNotBlank()) run { refresh() } },enabled=actor.isNotBlank(),modifier=Modifier.fillMaxWidth()) { Text("迁移、备份与处理进度") }
    if(!expanded) return
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text("运行状态",style=MaterialTheme.typography.titleSmall)
        OutlinedTextField(value=reserve,onValueChange={reserve=it.take(4)},singleLine=true,label={Text("为聊天和事务预留空间（MiB，32–2048）")})
        TextButton(enabled=!busy,onClick={run { withContext(Dispatchers.IO) { DailyMemoryResources.setReserve(context,requireNotNull(reserve.toIntOrNull())) }; message="预留空间已保存；不清理原记忆。" }}) { Text("保存容量预警设置") }
        OutlinedButton(enabled=!busy,onClick={run { poolOffset=0; pool=withContext(Dispatchers.IO) { DailyMemoryStore(context).pool(actor,null,0) } }}) { Text("查看记忆池（草稿）") }
        pool?.let { page ->
            val items=page.getJSONArray("items")
            for(i in 0 until items.length()) { val row=items.getJSONObject(i); Text("${row.optString("day")} · ${row.optString("state")} · ${row.optString("title",row.optString("id"))}",style=MaterialTheme.typography.bodySmall) }
            Text("草稿不是已确认事实。已入库标记按原话片段关联，需让AI读取pool_item核对。",style=MaterialTheme.typography.bodySmall)
            if(!page.isNull("next_offset")) TextButton(enabled=!busy,onClick={run { poolOffset=page.getInt("next_offset"); pool=withContext(Dispatchers.IO) { DailyMemoryStore(context).pool(actor,null,poolOffset) } }}) { Text("下一页草稿") }
        }
        OutlinedButton(enabled=!busy,onClick={run { threads=withContext(Dispatchers.IO) { DailyMemoryThreads(context).list(actor) } }}) { Text("查看未结事项") }
        threads?.let { page ->
            val entries=page.getJSONArray("items")
            for(i in 0 until entries.length()) { val entry=entries.getJSONObject(i)
                Text("${entry.getString("title")} · ${if(entry.getString("kind")=="conversation") "话题待续" else "事情待核对"} · ${if(entry.getString("horizon")=="short") "短期" else "长期"}\n下次核对 ${entry.getString("review_date")}\n${entry.getString("summary")}",style=MaterialTheme.typography.bodySmall)
                TextButton(enabled=!busy,onClick={run { thread=withContext(Dispatchers.IO) { DailyMemoryThreads(context).get(actor,entry.getString("id"),0) } }}) { Text("查阅衔接与来源索引") }
            }
            if(!page.isNull("next_offset")) TextButton(enabled=!busy,onClick={run { threads=withContext(Dispatchers.IO) { DailyMemoryThreads(context).list(actor,page.getInt("next_offset")) } }}) { Text("下一页未结事项") }
        }
        thread?.let { entry ->
            Text(entry.getString("summary"),style=MaterialTheme.typography.bodyMedium)
            val refs=entry.getJSONArray("references")
            for(i in 0 until refs.length()) Text("${refs.getJSONObject(i).getString("kind")} · ${refs.getJSONObject(i).getString("id")}",style=MaterialTheme.typography.bodySmall)
            if(!entry.isNull("next_offset")) TextButton(enabled=!busy,onClick={run { thread=withContext(Dispatchers.IO) { DailyMemoryThreads(context).get(actor,entry.getString("id"),entry.getInt("next_offset")) } }}) { Text("下一页关联来源") }
        }
        Text("迁移旧历史",style=MaterialTheme.typography.titleSmall)
        Text("程序分批搬运，保留原编号、日期和原始字段。迁入不算今天发生，不增加互动天数。旧资料不删除。",style=MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled=!busy,onClick={run { DailyMemoryTransfer(context).stageLegacy(actor); message="旧本地库已暂存，请核对归属和总量后开始搬运。" }}) { Text("读取本助手原本地库") }
        OutlinedTextField(value=source,onValueChange={source=it.take(80)},singleLine=true,label={Text("OB来源实例名（同一库重导保持一致）")})
        OutlinedButton(enabled=!busy,onClick={obLauncher.launch(arrayOf("application/zip","application/octet-stream"))}) { Text("选择OB完整导出包") }
        val jobs=imports?.optJSONArray("items")
        if(jobs!=null) for(i in 0 until jobs.length()) {
            val job=jobs.getJSONObject(i); Text("${job.getString("source")} · ${job.getString("state")} · ${job.getInt("completed")}/${job.getInt("total")}\n${job.optString("error")}",style=MaterialTheme.typography.bodySmall)
            TextButton(enabled=!busy,onClick={run { importJob=job.getString("id"); importItems=withContext(Dispatchers.IO) { DailyMemoryTransfer(context).items(actor,importJob,0) } }}) { Text("查阅本批记录") }
            if(job.getString("state") in setOf("ready","paused","importing")) Row {
                TextButton(enabled=!busy,onClick={run { withContext(Dispatchers.IO) { DailyMemoryTransfer(context).adopt(actor,job.getString("id")) }; message="已确认归入当前助手，后台按断点分批搬运。" }}) { Text("确认归属并继续") }
                TextButton(enabled=!busy,onClick={run { withContext(Dispatchers.IO) { DailyMemoryTransfer(context).pause(actor,job.getString("id")) } }}) { Text("暂停搬运") }
            }
        }
        importItems?.let { page ->
            val entries=page.getJSONArray("items")
            for(i in 0 until entries.length()) { val entry=entries.getJSONObject(i)
                Text("${entry.getString("title")} · ${entry.getString("state")}\n${entry.optString("error")}",style=MaterialTheme.typography.bodySmall)
                TextButton(enabled=!busy,onClick={run { rawId=entry.getString("id"); raw=withContext(Dispatchers.IO) { DailyMemoryTransfer(context).original(actor,rawId,0) } }}) { Text("查看原始资料") }
            }
            if(!page.isNull("next_offset")) TextButton(enabled=!busy,onClick={run { importItems=withContext(Dispatchers.IO) { DailyMemoryTransfer(context).items(actor,importJob,page.getInt("next_offset")) } }}) { Text("下一页迁移记录") }
        }
        raw?.let { entry ->
            Text(entry.getString("original_fragment"),style=MaterialTheme.typography.bodySmall)
            if(!entry.isNull("next_offset")) TextButton(enabled=!busy,onClick={run { raw=withContext(Dispatchers.IO) { DailyMemoryTransfer(context).original(actor,rawId,entry.getInt("next_offset")) } }}) { Text("继续读取原始资料") }
        }
        Text("加密备份与恢复",style=MaterialTheme.typography.titleSmall)
        Text("备份包括原话、正式记忆、历史版本、池和已入库回执；外部附件与向量不包含。仅恢复记忆资料，不恢复权限、登录凭据或执行队列。",style=MaterialTheme.typography.bodySmall)
        OutlinedTextField(value=password,onValueChange={password=it.take(256)},singleLine=true,visualTransformation=PasswordVisualTransformation(),label={Text("备份/恢复口令（至少12字符，另行保管）")})
        Button(enabled=!busy && password.length>=12,onClick={run { file=DailyMemoryBackup(context).export(actor,password.toCharArray()); exportLauncher.launch(requireNotNull(file).name) }}) { Text("验证并导出加密备份") }
        OutlinedButton(enabled=!busy && password.length>=12,onClick={restoreLauncher.launch(arrayOf("application/octet-stream","*/*"))}) { Text("选择旧备份并检查") }
        stagedRestore?.let { id -> OutlinedButton(enabled=!busy,onClick={run { DailyMemoryBackup(context).restore(actor,id); stagedRestore=null; message="记忆资料恢复完成，原有较新记录保留。语义向量需要按当前模型重建，可能产生模型费用。" }}) { Text("恢复已验证的记忆资料") } }
        OutlinedTextField(value=hours,onValueChange={hours=it.take(3)},label={Text("自动备份间隔（小时，6–168）")},singleLine=true)
        OutlinedTextField(value=keep,onValueChange={keep=it.take(2)},label={Text("保留完整备份份数（2–30）")},singleLine=true)
        Row {
            TextButton(enabled=!busy && password.length>=12,onClick={run { withContext(Dispatchers.IO) { DailyMemoryBackupSchedule(context).configure(actor,password.toCharArray(),requireNotNull(hours.toIntOrNull()),requireNotNull(keep.toIntOrNull())) }; message="自动本机备份已启用；设备丢失仍需设备外副本。" }}) { Text("启用自动备份") }
            TextButton(enabled=!busy,onClick={run { withContext(Dispatchers.IO) { DailyMemoryBackupSchedule(context).disable(actor) }; message="已关闭自动备份，已有副本保留。" }}) { Text("关闭自动备份") }
        }
        backup?.getJSONArray("items")?.let { list -> for(i in 0 until minOf(3,list.length())) { val row=list.getJSONObject(i); Text("${row.getString("state")} · ${row.getString("id")}\n${row.optString("error")}",style=MaterialTheme.typography.bodySmall) } }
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
