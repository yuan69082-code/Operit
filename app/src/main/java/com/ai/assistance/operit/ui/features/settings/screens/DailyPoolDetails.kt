package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@Composable
private fun PoolRelated(
    label: String,
    read: (Int) -> PoolRows,
    detail: @Composable (JSONObject) -> Unit
) = PoolFold(label) {
    var page by remember { mutableIntStateOf(0) }
    val current = page
    PoolLoad(current, { read(current * POOL_PAGE) }) { rows ->
        if (rows.items.isEmpty()) PoolNote("没有可查看的记录。")
        rows.items.forEach { row ->
            HorizontalDivider()
            detail(row)
        }
        PoolArrows(current, rows.more) { page = it }
    }
}

@Composable
internal fun PoolSource(reader: DailyPoolReader, id: String, evidence: JSONObject? = null) {
    PoolLoad(id, { listOfNotNull(reader.source(id)) }) { rows ->
        val source = rows.singleOrNull()
        if (source == null) {
            PoolNote("本助手在这台设备上还查不到这段来源。")
            PoolTechnical("来源  $id")
            return@PoolLoad
        }
        val author = source.getString("author")
        val legacy = author == "legacy_record"
        val raw = source.getString("text")
        val quoteOk = evidence != null && poolQuoteMatches(source, evidence)
        val time = poolStamp(source.getLong("at"), reader.zone, dateOnly = legacy)
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${poolSourceLabel(source, quoteOk)} · 来源时间 $time", style = MaterialTheme.typography.labelLarge)
                if (author == "user" || author == "ai" || author == "assistant") {
                    PoolNote(if (poolCurrentChat(source)) "该私聊目前属于这位助手。"
                        else "这段内容来自本助手的存档，当前无法核对原私聊归属。")
                }
                if (legacy) PoolNote("这是旧档案里的记述，未核实为用户原话。")
                if (evidence != null && !quoteOk) PoolNote("未能核对引文、时间或说话者，请查看下方存档。")
                if (author == "tool_result") {
                    PoolNote("回执只说明工具返回的结果，无法据此判断事情已经办妥。")
                } else if (quoteOk) {
                    Text(requireNotNull(evidence).getString("quote"), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(raw, style = MaterialTheme.typography.bodyMedium)
                }
                if (author == "tool_result" || quoteOk && evidence?.optString("quote") != raw) {
                    PoolFold(if (author == "tool_result") "查看回执原文" else "查看整段来源") { Text(raw) }
                }
                if (legacy && source.getString("chat").startsWith("history:")) {
                    val item = source.getString("chat").removePrefix("history:")
                    PoolFold("查看旧档案原始字段") { PoolOriginal(reader, item) }
                }
                PoolTechnical("来源  $id\n摘要值  ${source.getString("digest")}")
            }
        }
    }
}

@Composable
private fun PoolEvidence(reader: DailyPoolReader, payload: JSONObject) {
    val sources = payload.poolArray("evidence")
    if (sources.isEmpty()) PoolNote("未找到这条草稿的来源。")
    sources.forEachIndexed { index, proof ->
        key(index) { PoolSource(reader, proof.getString("source"), proof) }
    }
}

@Composable
private fun PoolReceipts(actor: String, reader: DailyPoolReader, row: JSONObject) {
    val keys = row.poolReceipts()
    if (keys.isEmpty()) return
    var open by remember { mutableStateOf<JournalKey?>(null) }
    PoolLoad(keys, { keys.associateWith { reader.published(it) } }) { titles ->
        titles.forEach { (target, title) ->
            if (title == null) PoolNote("已登记，这台设备暂时查不到当时的版本。")
            else TextButton(onClick = { open = target }) { Text("查看正式记忆 · ${journalTitle(title)}") }
        }
        open?.let { target -> JournalOriginal(actor, null, target) { open = null } }
    }
}

@Composable
internal fun PoolDraft(actor: String, reader: DailyPoolReader, row: JSONObject, fromThread: Boolean = false) {
    val id = row.getString("id")
    val payload = JSONObject(row.getString("payload"))
    if (row.getString("state") == "deferred") {
        PoolLoad(id, { reader.effectiveDays() }) { days ->
            val remaining = row.getInt("review_after") - days
            PoolNote(if (remaining > 0) "再有 $remaining 个互动日就可以复核。" else "已到可复核的互动日。")
        }
    }
    payload.optJSONObject("continuation")?.let {
        PoolNote("草稿中的衔接线索 · ${it.optString("reason")}")
    }
    PoolReceipts(actor, reader, row)
    Text("这条草稿依据什么", style = MaterialTheme.typography.titleSmall)
    PoolEvidence(reader, payload)
    if (!fromThread) PoolRelated("关联事项", { reader.linkedThreads(id, it) }) {
        val card = poolThread(it)
        Text(card.title, style = MaterialTheme.typography.titleSmall)
        PoolNote("${card.day} · ${card.state}")
        Text(card.summary)
        if (card.reason.isNotBlank()) PoolNote(card.reason)
        PoolFold("查阅事项依据") { PoolThread(actor, reader, it) }
    }
    PoolHistory(reader, id, thread = false)
    PoolTechnical("草稿  $id\n批次  ${row.getString("batch")}\n版本  ${row.getInt("version")}\n${row.optString("result")}")
}

@Composable
internal fun PoolThread(actor: String, reader: DailyPoolReader, row: JSONObject) {
    val id = row.getString("id")
    val payload = JSONObject(row.getString("payload"))
    val carry = row.getString("carry_date")
    if (carry.isNotBlank()) PoolNote("已标记在 $carry 衔接。实际提及情况取决于当时的对话。")
    val bindings = payload.poolArray("state_refs")
    if (bindings.isNotEmpty()) PoolNote("还关联了 ${bindings.size} 条状态记录。当前进度以各自页面为准。")
    PoolRelated("草稿与来源", { reader.references(id, it) }) { ref ->
        when {
            ref.getString("kind") == "source" -> PoolSource(reader, ref.getString("target"))
            ref.isNull("id") -> {
                PoolNote("这台设备还查不到关联草稿。")
                PoolTechnical(ref.getString("target"))
            }
            else -> {
                val draft = poolDraft(ref, reader.zone)
                Text(draft.title, style = MaterialTheme.typography.titleSmall)
                PoolNote("${draft.day} · ${draft.state} · ${draft.source}")
                PoolFold("查看草稿与引文") {
                    Text("${draft.summaryLabel} · ${draft.summary}")
                    if (draft.reason.isNotBlank()) PoolNote(draft.reason)
                    PoolDraft(actor, reader, ref, fromThread = true)
                }
            }
        }
    }
    PoolHistory(reader, id, thread = true)
    PoolTechnical("事项  $id\n版本  ${row.getInt("version")}\n${bindings.joinToString("\n")}")
}

@Composable
private fun PoolHistory(reader: DailyPoolReader, id: String, thread: Boolean) =
    PoolRelated("历史版本", { reader.history(id, thread, it) }) { prior ->
        val payload = JSONObject(prior.getString("payload"))
        val state = if (thread) threadStates[payload.getString("state")] ?: "已收尾"
            else draftStates.getValue(prior.getString("state"))
        Text(payload.getString("title"), style = MaterialTheme.typography.titleSmall)
        if (thread) {
            PoolNote("$state · 当时核对日 ${payload.getString("review_date")}")
            Text(payload.getString("summary"))
            PoolNote(payload.getString("reason"))
        } else {
            PoolNote("$state · ${poolStamp(prior.getLong("at"), reader.zone)} 变更前")
            Text(payload.getString("text"))
            PoolNote("变更原因 · ${prior.getString("reason")}")
            PoolFold("当时的引文") { PoolEvidence(reader, payload) }
        }
        PoolTechnical("版本  ${prior.getInt("version")}\n${prior.optString("result")}")
    }
