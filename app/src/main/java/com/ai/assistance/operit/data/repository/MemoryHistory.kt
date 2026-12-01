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
            .put("meaning", "提取时可见的原话范围，不代表其中每句话都支持这条记忆；需读取核实")
    }

    fun version(memory: Memory): Int = memory.properties.count {
        it.key.startsWith("$REVISION${memory.uuid}:")
    } + 1

    fun sources(memory: Memory) = JSONArray(memory.properties.filter { it.key.startsWith(SOURCE) }
        .map { JSONObject(it.value) })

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
        val revisions = memory.properties.filter { it.key.startsWith(REVISION) }
            .map { JSONObject(it.value) }
            .sortedWith(compareByDescending<JSONObject> { it.getLong("updated_at") }
                .thenByDescending { it.getInt("version") }.thenBy { it.getString("uuid") })
        val items = revisions.drop(offset).take(limit)
        return JSONObject().put("uuid", memory.uuid).put("title", memory.title)
            .put("current_version", version(memory)).put("offset", offset)
            .put("total", revisions.size).put("items", JSONArray(items))
            .put("next_offset", if (offset + items.size < revisions.size) offset + items.size else JSONObject.NULL)
            .put("source_windows", sources(memory))
            .put("rules", "历史为当时记录，不能当成当前偏好；analysis_window 仅定位原话。未保存的旧版本不能推测补造。")
    }
}
