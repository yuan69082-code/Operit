package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.core.memory.DailyMemoryIndex
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random

/** One bounded, read-only catalogue shared by the picker and random dream draw. */
internal class DreamMaterialCatalog(private val context: Context, private val role: String) {
    private val store = CompanionStore(context)
    init {
        SubjectStateBoundary.scope(role, "internal-state")
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
    }
    companion object {
        val kinds = linkedMapOf("chat" to "聊天", "summary" to "摘要", "memory" to "记忆库",
            "library" to "资料库", "reading" to "阅读资料与随记", "diary" to "书房日记", "todo" to "待办")
        fun slice(text: String, start: Int, count: Int = 600): String {
            val length = text.codePointCount(0, text.length)
            require(start in 0..length && count in 1..600) { "片段位置已变化，请刷新原文" }
            return text.substring(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, minOf(length, start + count)))
        }
    }
    private fun brief(id: String, title: String, at: Long, text: String) = JSONObject()
        .put("id", id).put("title", title).put("at", at).put("preview", text.take(180))
    private fun pageOf(rows: JSONArray, total: Long, offset: Int) = JSONObject().put("items", rows).put("total", total)
        .put("next_offset", if (offset.toLong() + rows.length() < total) offset + rows.length() else JSONObject.NULL)

    suspend fun page(kind: String, query: String = "", from: Long = 0, until: Long = Long.MAX_VALUE,
                     offset: Int = 0, limit: Int = 12): JSONObject = withContext(Dispatchers.IO) {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        require(kind in kinds && offset >= 0 && limit in 1..12 && from < until)
        if (kind == "chat" || kind == "summary") {
            val (total, rows) = ChatHistoryManager.getInstance(context).dreamMaterialPage(role, kind == "summary", query, from, until, offset, limit)
            return@withContext pageOf(JSONArray(rows.map { brief(it.id.toString(), it.title, it.at, it.text) }), total, offset)
        }
        if (kind == "memory") {
            val (total, rows) = DailyMemoryIndex(context).dreamPage(role, query, from, until, offset, limit)
            return@withContext pageOf(JSONArray(rows), total, offset).apply {
                if (total == 0L) put("notice", "当前助手的记忆库中没有符合条件的已入库记忆。今日池草稿不参与取材。")
            }
        }
        if (kind == "reading" && store.researchActive(role)) return@withContext RoomRemovals(context, role).locked {
            store.withResearch(role) { it.dreamResearchPage("entry", query, from, until, offset, limit) }
        }
        if (kind == "todo" && store.researchActive(role)) return@withContext store.withResearch(role) {
            it.dreamResearchPage("task", query, from, until, offset, limit)
        }
        var count = 0L
        val result = JSONArray()
        val coroutine = currentCoroutineContext()
        visit(kind) { row ->
            coroutine.ensureActive()
            val text = prose(kind, row)
            val at = date(row)
            if (text.isNotBlank() && at >= from && at < until && (query.isBlank() ||
                    row.optString("title").contains(query, true) || text.contains(query, true))) {
                if (count >= offset && result.length() < limit) result.put(brief(row.getString("id"), row.optString("title"), at, text))
                count++
            }
        }
        pageOf(result, count, offset)
    }

    private fun date(row: JSONObject): Long = if (row.has("date"))
        LocalDate.parse(row.getString("date")).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        else row.optLong("updated", row.optLong("added", row.optLong("created")))

    private fun visit(kind: String, visitor: (JSONObject) -> Unit) {
        when (kind) {
            "library" -> store.visitDreamRows("role:$role", "library", visitor)
            "todo" -> store.visitDreamRows("role:$role", "todos", visitor)
            "diary", "reading" -> RoomRemovals(context, role).locked {
                val diary = kind == "diary"
                store.visitDreamRows(if (diary) "diary-index:$role" else "reading:$role", if (diary) "items" else "entries") { index ->
                    val id = index.getString("id")
                    val row = store.read(if (diary) "diary:$role:$id" else "reading-entry:$role:$id")
                    if (!row.optBoolean("_room_deleted") && row.optString("owner") == role && row.optString("id") == id) visitor(row)
                }
            }
            else -> error("不支持的素材区块")
        }
    }
    private fun prose(kind: String, row: JSONObject): String = when (kind) {
        "library" -> row.optString("content") // File-only entries must first be read/imported by the existing library.
        "diary" -> row.optString("text")
        "reading" -> listOf("body", "summary", "note", "user_note").mapNotNull { key ->
            row.optString(key).takeIf { it.isNotBlank() }?.let { "$key\n$it" }
        }.joinToString("\n\n")
        "todo" -> listOf("title", "detail", "goal", "plan", "materials", "conclusion", "next", "blocker", "status").mapNotNull { key ->
            row.optString(key).takeIf { it.isNotBlank() }?.let { "$key：$it" }
        }.joinToString("\n")
        else -> error("不支持的素材区块")
    }

    suspend fun fragment(kind: String, id: String, start: Int = 0): JSONObject = withContext(Dispatchers.IO) {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        require(kind in kinds && start >= 0)
        val title: String
        val part: String
        val total: Int
        val locator = JSONObject().put("owner", role).put("kind", kind).put("id", id).put("start", start)
        if (kind == "chat" || kind == "summary") {
            val row = ChatHistoryManager.getInstance(context).dreamMaterialFragment(role, kind == "summary", id.toLong(), start)
            title = row.title; part = ChatUtils.removeThinkingContent(row.text); total = row.totalChars
            locator.put("chat", row.chat).put("at", row.at)
        } else {
            val text: String
            if (kind == "memory") {
                val row = requireNotNull(DailyMemoryIndex(context).row(role, id)) { "当前助手的记忆库中找不到这条已入库记忆，请刷新" }
                title = row.getString("title")
                text = row.getString("text")
                locator.put("at", row.getLong("source_at")).put("version", row.getInt("version"))
            } else {
                val row = if (kind == "diary") {
                    AssistantRoom(context, role).diary(id).also { locator.put("version", it.getLong("version")) }
                } else if (kind == "reading") {
                    ReadingRoom(context, role).entry(id).also { locator.put("version", it.optLong("_research_revision")) }
                } else if (kind == "todo" && store.researchActive(role)) store.withResearch(role) {
                    requireNotNull(it.researchRow("task", id)) { "原文已不存在" }
                } else {
                    var found: JSONObject? = null
                    visit(kind) { if (it.optString("id") == id) found = it }
                    requireNotNull(found) { "原文已不存在或不属于当前助手" }
                }
                title = row.optString("title"); text = prose(kind, row)
            }
            total = text.codePointCount(0, text.length); part = slice(text, start)
        }
        JSONObject().put("id", "$kind:$id:$start").put("record_id", id).put("owner", role).put("kind", kind)
            .put("title", title).put("text", part).put("start", start).put("total_chars", total)
            .put("next_start", if (start + 600 < total) start + 600 else JSONObject.NULL)
            .put("locator", locator).put("source_hash", InnerStructure.hash(part)).put("excerpt", total > 600)
    }

    suspend fun sample(allowed: Set<String> = kinds.keys, random: Random = Random.Default,
                       usedMemory: Set<String> = emptySet()): List<JSONObject> {
        require(allowed.all { it in kinds })
        val result = mutableListOf<JSONObject>()
        // One candidate per source family, then shuffle. A large chat history cannot crowd out diaries/todos.
        for (kind in allowed.shuffled(random)) {
            currentCoroutineContext().ensureActive()
            val first = page(kind, limit = 1)
            val total = first.getLong("total")
            if (total == 0L) continue
            val offset = random.nextLong(total.coerceAtMost(Int.MAX_VALUE.toLong())).toInt()
            val row = if (kind == "memory" && usedMemory.isNotEmpty()) {
                // At most one page, even when every published memory has been used.
                val size = minOf(total, usedMemory.size + 1L, 12L).toInt()
                val start = minOf(offset.toLong(), total - size).toInt()
                DreamInspiration.preferFresh(page(kind, offset = start, limit = size)
                    .getJSONArray("items").objects(), usedMemory, random)
            } else {
                val rows = if (offset == 0) first else page(kind, offset = offset, limit = 1)
                rows.getJSONArray("items").optJSONObject(0)
            } ?: continue // Concurrent deletion: no reroll loop.
            val beginning = fragment(kind, row.getString("id"))
            val length = beginning.getInt("total_chars")
            val start = if (length <= 600) 0 else random.nextInt((length + 599) / 600) * 600
            val chosen = if (start == 0) beginning else fragment(kind, row.getString("id"), start)
            if (chosen.getString("text").isNotBlank()) result += chosen
        }
        return result
    }
}
