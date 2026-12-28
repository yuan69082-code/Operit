package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.core.memory.memoryRows
import org.json.JSONObject

@Composable
internal fun JournalSource(archive: JournalArchive, proof: JournalProof, zone: java.time.ZoneId) {
    val source = proof.source
    val point = proof.point
    val quote = point.optString("quote")
    val author = source?.optString("author")
    val label = when (author) {
        "group_user" -> "群聊中选取的用户发言"
        "assistant", "ai" -> "当时的回复"
        "legacy_record" -> "历史迁入的陈述"
        "tool", "tool_result" -> "操作回执"
        else -> "存档引文"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (source?.optBoolean("verified_user") == true) JournalQuotation(quote)
        else {
            Text(label, style = MaterialTheme.typography.titleSmall)
            SelectionContainer { Text(quote) }
        }
        if (source == null) Text("暂时无法在本机原件中核对这段引文。", style = MaterialTheme.typography.bodySmall)
        else {
            if (author == "legacy_record") Text(journalDay(source.optLong("at"), zone), style = MaterialTheme.typography.labelSmall)
            else if (source.optLong("at") > 0) Text(privateTime(source.getLong("at")), style = MaterialTheme.typography.labelSmall)
            if (author == "user" && !source.optBoolean("verified_user"))
                Text("原会话归属尚未核对。", style = MaterialTheme.typography.bodySmall)
            if (source.getString("text") != quote) PrivateFold("查看原文片段") {
                SelectionContainer { Text(source.getString("text")) }
            }
            val chat = source.optString("chat")
            if (author == "legacy_record" && chat.startsWith("history:") && chat.length > 8)
                PrivateFold("查看迁入的原始档案") {
                    var offset by remember { mutableIntStateOf(0) }
                    JournalLoad(offset, "原始分片还没读到。可到整理与备份核对同步进度。",
                        { archive.original(chat.removePrefix("history:"), offset) }) { raw ->
                        Text("第 ${offset + 1} 段", style = MaterialTheme.typography.labelLarge)
                        SelectionContainer { Text(raw.getString("original_fragment")) }
                        JournalPager(offset, !raw.isNull("next_offset"), 1, "原档") { offset = it }
                    }
                }
        }
        PrivateFold("来源技术详情") {
            Text("来源 ${point.optString("source")} · 位置 ${point.optInt("start", -1)}")
            if (point.has("point_id")) Text(point.getString("point_id"))
        }
    }
}

@Composable
internal fun JournalEffects(archive: JournalArchive, point: JournalKey, item: JSONObject) {
    val window = rememberJournalWindow(archive.actor)
    key(archive.actor, point, window) { WindowEffects(archive, point, item, window) }
}

@Composable
private fun WindowEffects(archive: JournalArchive, point: JournalKey, item: JSONObject, window: String?) {
    val actor = archive.actor
    var offset by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<Pair<String, PrivateRecordReference>?>(null) }
    Text("只看当前私聊窗口。有材料送达或查阅记录，也不能据此断定采纳了它。", style = MaterialTheme.typography.bodySmall)
    JournalLoad(offset, "当前私聊窗口的后续记录暂时无法读取。", { archive.effects(point, offset).also { check(it.first == window) } }) { (chat, page) ->
        val refs = item.optJSONArray("state_refs")?.memoryRows().orEmpty()
        if (refs.isNotEmpty()) {
            Text("记下时关联的记录", style = MaterialTheme.typography.titleSmall)
            for (ref in refs) {
                // A dm_binding row is owned by the actor selected in the index.
                val origin = JSONObject(ref.toString()).apply { if (!has("owner")) put("owner", actor) }
                val pointer = PrivateRecordReference.read(actor, origin)
                val name = privateReferenceNames[origin.optString("kind")] ?: "相关记录"
                if (pointer != null) TextButton(onClick = { selected = chat to pointer }) { Text("看当时的$name") }
                else Text("$name · 请到原模块核对")
            }
        }
        val events = page.take(8).filter { row ->
            row.optJSONObject("origin")?.let { JournalKey.fromOrigin(actor, it, chat) } == point ||
                row.optJSONObject("target")?.let { JournalKey.fromOrigin(actor, it, chat) } == point
        }
        if (events.isEmpty()) Text("这一页没有这份原件的回想记录。")
        for (event in events) {
            val from = event.getJSONObject("origin")
            val forward = JournalKey.fromOrigin(actor, from, chat) == point
            val other = if (forward) event.optJSONObject("target") else from
            val action = recallEventNames[event.optString("kind")] ?: "回想记录"
            Text("${privateTime(event.optLong("at"))} · $action")
            val pointer = other?.takeIf { visibleJournalOrigin(actor, chat, it) }?.let { PrivateRecordReference.read(actor, it) }
            if (pointer != null) {
                val name = privateReferenceNames[pointer.kind] ?: "原件"
                TextButton(onClick = { selected = chat to pointer }) {
                    Text(if (forward) "查看后续$name" else "查看来源$name")
                }
            }
        }
        JournalPager(offset, page.size > 8, 8, "回想") { offset = it }
    }
    selected?.let { (chat, pointer) -> PrivateReferencedRecord(actor, chat, pointer) { selected = null } }
}
