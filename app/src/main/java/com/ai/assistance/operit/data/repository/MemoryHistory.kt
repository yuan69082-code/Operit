package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.data.model.Memory
import com.ai.assistance.operit.data.model.MemoryProperty
import org.json.JSONArray
import org.json.JSONObject

/** History stays in the existing memory space and is only read on demand. */
object MemoryHistory {
    const val REVISION = "continuity:revision:"
    const val ORIGIN = "continuity:origin:"
    const val SOURCE = "continuity:source:"

    data class SourceWindow(val chatId: String, val from: Long, val to: Long) {
        init { require(chatId.isNotBlank() && from > 0 && to >= from) }
        fun json() = JSONObject().put("chat_id", chatId).put("from", from).put("to", to)
            .put("kind", "analysis_window").put("tool", "group_chat")
            .put("action", "history").put("after", from).put("end", to)
            .put("meaning", "本次提取对应的聊天范围，可能含未送入模型的邻近消息；不代表逐句证据，需读取核实")
    }

    fun version(memory: Memory): Int = memory.properties.count {
        it.key.startsWith("$REVISION${memory.uuid}:")
    } + 1

    fun sources(memory: Memory) = JSONArray(memory.properties.filter { it.key.startsWith(SOURCE) }
        .map { JSONObject(it.value) })

    fun sourcePreview(memory: Memory): List<String> = memory.properties.filter { it.key.startsWith(SOURCE) }
        .takeLast(2).map { it.value }

    fun revisions(memory: Memory): List<JSONObject> = memory.properties.filter { it.key.startsWith(REVISION) }
        .map { JSONObject(it.value) }

    fun searchableText(memory: Memory): String = buildString {
        append(memory.content)
        revisions(memory).forEach { append('\n').append(it.getString("title")).append('\n').append(it.getString("content")) }
    }

    /** Current understanding and a relevant old detail remain explicitly separate. */
    fun recall(memory: Memory, terms: List<String>, limit: Int = 700): String {
        val history = revisions(memory).filter { it.getString("content") != memory.content }
        val match = ChineseRecall.rank(history.mapIndexed { i, row ->
            ChineseRecall.Document(i.toLong(), row.getString("title"), row.getString("content"))
        }, terms).firstOrNull()
        if (match == null) return ChineseRecall.excerpt(memory.content, terms, limit - 2)
        val old = history[match.id.toInt()]
        val heading = "\n旧记录（非当前事实；uuid=${old.getString("uuid")} v${old.getInt("version")}，保存于${old.getLong("updated_at")}）：\n"
        val current = "当前记录：" + ChineseRecall.excerpt(memory.content, terms, minOf(220, limit / 3))
        val remaining = (limit - current.length - heading.length - 2).coerceAtLeast(20)
        return (current + heading + ChineseRecall.excerpt(old.getString("content"), terms, remaining)).take(limit)
    }

    fun changed(before: Memory, after: Memory): Boolean =
        before.title != after.title || before.content != after.content ||
            before.contentType != after.contentType || before.source != after.source ||
            before.credibility != after.credibility || before.importance != after.importance

    fun snapshot(memory: Memory, reason: String): MemoryProperty = MemoryProperty(
        key = "$REVISION${memory.uuid}:${version(memory)}",
        value = JSONObject().put("uuid", memory.uuid).put("version", version(memory))
            .put("title", memory.title).put("content", memory.content)
            .put("content_type", memory.contentType).put("source", memory.source)
            .put("created_at", memory.createdAt.time).put("updated_at", memory.updatedAt.time)
            .put("credibility", memory.credibility).put("importance", memory.importance)
            .put("reason", reason).put("source_windows", sources(memory)).toString()
    )

    fun copyMissing(target: Memory, properties: Iterable<MemoryProperty>) {
        val existing = target.properties.map { it.key to it.value }.toMutableSet()
        properties.forEach { if (existing.add(it.key to it.value)) {
            target.properties.add(MemoryProperty(key = it.key, value = it.value))
        } }
    }

    fun addSource(memory: Memory, source: SourceWindow?) {
        if (source == null) return
        copyMissing(memory, listOf(MemoryProperty(
            key = "$SOURCE${source.chatId}:${source.from}:${source.to}", value = source.json().toString())))
    }

    fun page(memory: Memory, offset: Int, limit: Int = 3): JSONObject {
        require(offset >= 0 && limit in 1..10)
        val revisions = revisions(memory)
            .sortedWith(compareByDescending<JSONObject> { it.getLong("updated_at") }
                .thenByDescending { it.getInt("version") }.thenBy { it.getString("uuid") })
        val items = revisions.drop(offset).take(limit).map { original ->
            JSONObject(original.toString()).apply {
                val text = getString("content")
                put("content", text.take(1200)).put("excerpt", text.length > 1200)
                remove("source_windows")
                put("detail", "get_memory_by_title uuid=${getString("uuid")} history=true revision=${getInt("version")} offset=0")
            }
        }
        return JSONObject().put("uuid", memory.uuid).put("title", memory.title)
            .put("current_version", version(memory)).put("offset", offset)
            .put("total", revisions.size).put("items", JSONArray(items))
            .put("next_offset", if (offset + items.size < revisions.size) offset + items.size else JSONObject.NULL)
            .put("source_windows", JSONArray(sourcePreview(memory).map { JSONObject(it) }))
            .put("rules", "历史为当时记录，不能当成当前偏好；analysis_window 仅定位原话。未保存的旧版本不能推测补造。")
    }

    fun read(memory: Memory, originUuid: String, revision: Int, offset: Int): JSONObject {
        val snapshot = memory.properties.singleOrNull { it.key == "$REVISION$originUuid:$revision" }
            ?: error("旧版本不存在或版本不唯一，请先分页查看历史，不能推测原文")
        val page = com.ai.assistance.operit.core.chat.HistoryTextPage.read(snapshot.value, offset)
        return JSONObject().put("uuid", originUuid).put("revision", revision).put("text", page.text)
            .put("total_characters", page.total).put("next_offset", page.next ?: JSONObject.NULL)
            .put("complete", page.next == null).put("format", "preserved_revision_json")
    }
}
