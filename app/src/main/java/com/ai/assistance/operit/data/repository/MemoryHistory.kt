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
    const val MESSAGE = "continuity:message:"
    const val CHANGE = "continuity:change:"

    data class SourceMessage(val at: Long, val role: String, val variant: Int, val text: String) {
        val digest: String get() = digest(text)
        fun key(chatId: String) = "$chatId:$at:$variant:$digest"
        fun json(chatId: String) = JSONObject().put("key", key(chatId)).put("chat_id", chatId)
            .put("message_at", at).put("role", role).put("variant", variant).put("sha256", digest)
            .put("text", text).put("search_text", visibleText(text)).put("kind", "preserved_message_version")
    }

    fun visibleText(text: String): String = com.ai.assistance.operit.util.ChatUtils.removeThinkingContent(
        com.ai.assistance.operit.util.ChatUtils.stripGeminiThoughtSignatureMeta(
            text.replace(Regex("<attachment\\b[\\s\\S]*?</attachment>", RegexOption.IGNORE_CASE), " ")))
        .replace(com.ai.assistance.operit.util.ChatMarkupRegex.pruneToolResultContentPattern, "[工具结果见实际操作来源]")

    fun digest(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    data class SourceWindow(val chatId: String, val from: Long, val to: Long,
                           val messages: List<SourceMessage> = emptyList(),
                           val binding: MemoryTaskBinding? = null) {
        companion object {
            fun capture(chatId: String, messages: List<com.ai.assistance.operit.data.model.ChatMessage>) = SourceWindow(
                chatId, messages.minOf { it.timestamp }, messages.maxOf { it.timestamp },
                messages.filter { it.sender in setOf("user", "ai", "assistant") }
                    .map { SourceMessage(it.timestamp, it.sender, it.selectedVariantIndex, it.content) })
        }
        init { require(chatId.isNotBlank() && from > 0 && to >= from) }
        internal suspend fun checkBinding(context: android.content.Context, target: String) {
            requireNotNull(binding) { MemoryTaskBinding.UNKNOWN }.requireCurrent(context, target, chatId)
        }

        internal suspend fun <T> commitBound(context: android.content.Context, target: String, write: suspend () -> T): T =
            com.ai.assistance.operit.data.preferences.CharacterCardManager.getInstance(context).withStableMemoryBinding {
                checkBinding(context, target)
                write()
            }

        fun select(keys: List<String>): SourceWindow {
            require(keys.distinct().size == keys.size && keys.all { key -> messages.any { it.key(chatId) == key } }) {
                "记忆依据必须来自本次实际提供的消息版本"
            }
            require(messages.isEmpty() || keys.isNotEmpty()) { "记忆变更缺少具体消息依据" }
            return copy(messages = messages.filter { it.key(chatId) in keys })
        }
        fun json() = JSONObject().put("chat_id", chatId).put("from", from).put("to", to)
            .put("kind", "analysis_window").put("tool", "group_chat")
            .put("action", "history").put("after", from).put("end", to)
            .put("message_keys", JSONArray(messages.map { it.key(chatId) }))
            .put("meaning", "聊天范围仅定位；message_keys是提取器引用的实际消息版本，仍须核实是否支持具体结论")
    }

    fun version(memory: Memory): Int = memory.properties.firstOrNull { it.key == "daily:version" }?.value?.toInt()
        ?: (memory.properties.count { it.key.startsWith("$REVISION${memory.uuid}:") } + 1)

    fun sources(memory: Memory) = JSONArray(memory.properties.filter { it.key.startsWith(SOURCE) }
        .map { JSONObject(it.value) })

    fun sourcePreview(memory: Memory): List<String> = memory.properties.filter { it.key.startsWith(SOURCE) }
        .takeLast(2).map { it.value }

    fun sourceKeys(memory: Memory): List<String> = memory.properties.filter { it.key.startsWith(MESSAGE) }
        .map { it.key.removePrefix(MESSAGE) }.distinct()

    fun sourceIdentities(memory: Memory, terms: List<String> = emptyList()): List<String> {
        val messages = memory.properties.filter { it.key.startsWith(MESSAGE) }.map { JSONObject(it.value) }
        val matches = ChineseRecall.rank(messages.mapIndexed { i, row ->
            ChineseRecall.Document(i.toLong(), "", row.getString("search_text"))
        }, terms)
        val selected = if (terms.isEmpty()) messages.takeLast(3) else matches.take(1).map { messages[it.id.toInt()] }
        return selected.map { "chat:${it.getString("chat_id")}:${it.getLong("message_at")}" }.distinct()
    }

    fun provenanceStatus(memory: Memory): String = when {
        sourceKeys(memory).isNotEmpty() -> "message_versions_preserved"
        memory.properties.any { it.key.startsWith(SOURCE) } -> "window_only_unverified"
        else -> "legacy_source_unverified"
    }

    fun sourcePage(memory: Memory, key: String, offset: Int): JSONObject {
        val raw = memory.properties.singleOrNull { it.key == MESSAGE + key }
            ?: error("没有保存这个消息版本，不能推测原话")
        val page = com.ai.assistance.operit.core.chat.HistoryTextPage.read(raw.value, offset)
        return JSONObject().put("source_key", key).put("text", page.text).put("total_characters", page.total)
            .put("next_offset", page.next ?: JSONObject.NULL).put("complete", page.next == null)
    }

    fun revisions(memory: Memory): List<JSONObject> = memory.properties.filter { it.key.startsWith(REVISION) }
        .map { JSONObject(it.value) }

    fun searchableText(memory: Memory): String = buildString {
        append(memory.content)
        memory.properties.filter { it.key.startsWith(MESSAGE) }.forEach {
            append('\n').append(JSONObject(it.value).getString("search_text"))
        }
        revisions(memory).forEach { append('\n').append(it.getString("title")).append('\n').append(it.getString("content")) }
    }

    /** Current understanding and a relevant old detail remain explicitly separate. */
    fun recall(memory: Memory, terms: List<String>, limit: Int = 700): String {
        val originals = memory.properties.filter { it.key.startsWith(MESSAGE) }.map { JSONObject(it.value) }
        val originalMatch = ChineseRecall.rank(originals.mapIndexed { i, row ->
            ChineseRecall.Document(i.toLong(), "", row.getString("search_text"))
        }, terms).firstOrNull()
        if (originalMatch != null) {
            val original = originals[originalMatch.id.toInt()]
            val heading = "\n原消息节选（当时表达，非当前事实；${original.getString("role")}，消息时间=${original.getLong("message_at")}）：\n"
            val current = "当前记录：" + ChineseRecall.excerpt(memory.content, terms, minOf(220, limit / 3))
            return (current + heading + ChineseRecall.excerpt(original.getString("search_text"), terms,
                (limit - current.length - heading.length - 2).coerceAtLeast(20))).take(limit)
        }
        val history = revisions(memory).filter { it.getString("content") != memory.content }
        val match = ChineseRecall.rank(history.mapIndexed { i, row ->
            ChineseRecall.Document(i.toLong(), row.getString("title"), row.getString("content"))
        }, terms).firstOrNull()
        if (match == null) return ChineseRecall.excerpt(memory.content, terms, limit - 2)
        val old = history[match.id.toInt()]
        val validity = if (old.optString("replaced_by_kind") == "correction") "已纠正的错误记录，不能作为过去或现在的事实" else "非当前事实"
        val heading = "\n旧记录（$validity；uuid=${old.getString("uuid")} v${old.getInt("version")}，保存于${old.getLong("updated_at")}）：\n"
        val current = "当前记录：" + ChineseRecall.excerpt(memory.content, terms, minOf(220, limit / 3))
        val remaining = (limit - current.length - heading.length - 2).coerceAtLeast(20)
        return (current + heading + ChineseRecall.excerpt(old.getString("content"), terms, remaining)).take(limit)
    }

    fun changed(before: Memory, after: Memory): Boolean =
        before.title != after.title || before.content != after.content ||
            before.contentType != after.contentType || before.source != after.source ||
            before.credibility != after.credibility || before.importance != after.importance

    fun snapshot(memory: Memory, reason: String, replacementKind: String = "unspecified"): MemoryProperty = MemoryProperty(
        key = "$REVISION${memory.uuid}:${version(memory)}",
        value = JSONObject().put("uuid", memory.uuid).put("version", version(memory))
            .put("title", memory.title).put("content", memory.content)
            .put("content_type", memory.contentType).put("source", memory.source)
            .put("created_at", memory.createdAt.time).put("updated_at", memory.updatedAt.time)
            .put("credibility", memory.credibility).put("importance", memory.importance)
            .put("reason", reason).put("replaced_by_kind", replacementKind).put("source_windows", sources(memory))
            .apply {
                val metadata = memory.properties.filter { it.key.startsWith("daily:") && !it.key.startsWith("daily:source:") }
                if (metadata.isNotEmpty()) put("daily_metadata", JSONObject().apply { metadata.forEach { put(it.key, it.value) } })
            }
            .put("source_keys", JSONArray(sourceKeys(memory))).put("source_status", provenanceStatus(memory)).toString()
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
        copyMissing(memory, source.messages.map { MemoryProperty(key = MESSAGE + it.key(source.chatId), value = it.json(source.chatId).toString()) })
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
            .put("source_status", provenanceStatus(memory)).put("source_keys", JSONArray(sourceKeys(memory)))
            .put("changes", JSONArray(memory.properties.filter { it.key.startsWith(CHANGE) }.takeLast(10).map { JSONObject(it.value) }))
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
