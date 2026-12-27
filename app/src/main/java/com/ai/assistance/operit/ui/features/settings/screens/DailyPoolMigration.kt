package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun DailyPoolMigration(
    actor: String,
    revision: Int,
    busy: Boolean,
    adopt: (String) -> Unit,
    pause: (String) -> Unit
) = PoolAccess(actor) { reader ->
    var failures by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = failures, onClick = { failures = !failures }, label = { Text("只看异常批次") })
        TextButton(onClick = { refresh++ }) { Text("刷新进度") }
    }
    key(failures, revision, refresh) {
        val failedOnly = failures
        PoolPages({ reader.jobs(failedOnly, it) },
            if (failedOnly) "没有异常迁移批次。" else "还没有迁移批次。",
            { poolJob(it, reader.zone) }
        ) { job ->
            val id = job.getString("id")
            val state = job.getString("state")
            val problems = job.getInt("failed") > 0
            if (state == "failed") PoolProblem(job.getString("error"))
            if (state == "ready" || state == "paused" || state == "importing" && problems) {
                TextButton(enabled = !busy, onClick = { adopt(id) }) {
                    Text(if (state == "importing") "重置待搬运记录的重试次数" else "确认归属并继续")
                }
            }
            if (state == "importing") TextButton(enabled = !busy, onClick = { pause(id) }) { Text("暂停搬运") }
            if (job.getInt("total") > 0) {
                var errors by remember { mutableStateOf(failedOnly && problems) }
                if (problems) FilterChip(selected = errors, onClick = { errors = !errors },
                    label = { Text("只看异常记录") })
                val errorsOnly = errors
                key(id, errorsOnly) {
                    PoolPages({ reader.items(id, errorsOnly, it) }, "当前条件下没有记录。",
                        { poolItem(it, reader.zone) }
                    ) { item ->
                        val itemId = item.getString("id")
                        val attempts = item.getInt("attempts")
                        if (attempts > 0) {
                            PoolNote("已尝试 $attempts 次")
                            if (attempts < 3 && state == "importing" && item.getLong("retry_at") > 0)
                                PoolNote("最早可在 ${poolStamp(item.getLong("retry_at"), reader.zone)} 重试。")
                            PoolProblem(item.getString("error"))
                        }
                        if (item.optInt("position") > 0) PoolFold("查正式登记与检索状态") {
                            PoolRegistrations(actor, reader, itemId)
                        }
                        PoolFold("查看旧记录正文") { PoolBody(reader, itemId) }
                        PoolFold("查看原始资料") { PoolOriginal(reader, itemId) }
                        PoolTechnical("记录  $itemId\n原编号  ${item.getString("origin")}\n已处理位置  ${item.getInt("position")}")
                    }
                }
            }
            PoolTechnical("批次  $id\n来源  ${job.getString("source")}")
        }
    }
}

@Composable
private fun PoolBody(reader: DailyPoolReader, item: String) {
    var page by remember(reader, item) { mutableIntStateOf(0) }
    val current = page
    PoolLoad(Triple(reader, item, current), { requireNotNull(reader.body(item, current)) { "本机暂时查不到这条正文。" } }) {
        Text(it.getString("body"), style = MaterialTheme.typography.bodyMedium)
        PoolArrows(current, it.getInt("more") == 1) { page = it }
    }
}

@Composable
internal fun PoolOriginal(reader: DailyPoolReader, item: String) {
    var page by remember(reader, item) { mutableIntStateOf(0) }
    val current = page
    PoolLoad(Triple(reader, item, current), { listOfNotNull(reader.original(item, current)) }) { parts ->
        val part = parts.singleOrNull()
        if (part == null) {
            PoolNote("本机还没有这段原件，可查看同步进度。")
        } else {
            PoolNote("原始字段按片段保留，可能跨页。")
            Text(part.getString("raw"), style = MaterialTheme.typography.bodySmall)
            PoolTechnical("原编号  ${part.getString("origin")}\n摘要值  ${part.getString("digest")}")
        }
        PoolArrows(current, part?.getInt("last") == 0) { page = it }
    }
}

@Composable
private fun PoolRegistrations(actor: String, reader: DailyPoolReader, item: String) {
    var page by remember(reader, item) { mutableIntStateOf(0) }
    val current = page
    PoolLoad(Triple(reader, item, current), { reader.registrations(item, current * POOL_PAGE) }) { rows ->
        var selected by remember { mutableStateOf<JournalKey?>(null) }
        if (rows.items.isEmpty()) PoolNote("这台设备还没有可核对的分段登记。")
        else PoolNote("按原文顺序列出已搬运的分段。索引存在不代表某轮入选或被采纳。")
        rows.items.forEachIndexed { i, row ->
            val original = row.poolRegistration()
            val published = row.optInt("published")
            Text("第 ${current * POOL_PAGE + i + 1} 段", style = MaterialTheme.typography.titleSmall)
            when {
                original == null -> PoolNote("尚未核对到本助手的成功回执。")
                published < original.version -> PoolNote("已登记，本机尚未核对到对应的文字索引。")
                else -> {
                    val changes = if (published > original.version) "后来有修订，" else ""
                    val vectors = if (row.optInt("vector_present") == 1) "已存向量" else "未见向量"
                    PoolNote("已登记，${changes}当前可按文字检索 · $vectors")
                    TextButton(onClick = { selected = original }) { Text("看迁入时的记忆") }
                }
            }
            PoolTechnical("搬运起点 ${row.getLong("start")} · ${row.getString("receipt")}\n${row.getString("uuid")}")
        }
        PoolArrows(current, rows.more) { page = it }
        selected?.let { point -> JournalOriginal(actor, null, point) { selected = null } }
    }
}
