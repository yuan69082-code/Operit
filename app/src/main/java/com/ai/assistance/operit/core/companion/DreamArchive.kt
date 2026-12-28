package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Only keys are frozen. Updates can replace a SQLite rowid, but cannot move a dream in this view. */
internal const val DREAM_ARCHIVE_PAGE_SIZE = 8
internal const val DREAM_ARCHIVE_KEYS_QUERY =
    "SELECT kind,id,substr(payload,1,1024) FROM category_current WHERE scope=? AND kind IN ('dream','dream_process') ORDER BY rowid DESC"

internal data class DreamArchiveKey(val kind: String, val id: String, val at: Long = 0)

internal class DreamArchiveBrowse(val role: String, private val keys: List<DreamArchiveKey>) {
    fun between(start: Long, end: Long): DreamArchiveBrowse =
        DreamArchiveBrowse(role, keys.filter { it.at > 0 && it.at >= start && it.at < end })

    fun keysAt(offset: Int): List<DreamArchiveKey> {
        require(offset in 0..keys.size)
        return keys.subList(offset, offset + minOf(DREAM_ARCHIVE_PAGE_SIZE, keys.size - offset))
    }

    fun nextOffset(offset: Int): Int? = (offset + keysAt(offset).size).takeIf { it < keys.size }
}

internal class DreamArchive(private val context: Context) {
    private val store = CompanionStore(context)

    data class Segment(val actor: String, val text: String, val regions: List<String> = emptyList()) {
        fun json() = JSONObject().put("actor", actor).put("text", text).apply { if (regions.isNotEmpty()) put("source_regions", JSONArray(regions)) }
    }

    fun completedEnd(role: String, dream: JSONObject): Int {
        val id = dream.getString("id")
        // Include a committed tail even if a crash preceded the process cursor update.
        var completedEnd = dream.optInt("next_step")
        while (store.activityRead(role, "dream_step", "$id:$completedEnd")?.optString("status") == "completed") completedEnd++
        return completedEnd
    }

    fun segments(role: String, dream: JSONObject, offset: Int = 0, limit: Int = Int.MAX_VALUE): List<Segment> {
        if (dream.getString("storage_kind") == "dream") {
            return listOf(Segment("dream", dream.getJSONObject("content").getString("content")))
        }
        return processSegments(role, dream.getString("id"), offset, limit, completedEnd(role, dream))
    }

    private fun processSegments(role: String, id: String, offset: Int, limit: Int, completedEnd: Int): List<Segment> {
        val end = minOf(completedEnd.toLong(), offset.toLong() + limit).toInt()
        val rows = (offset until end).mapNotNull { store.activityRead(role, "dream_step", "$id:$it") }
        return rows.filter { it.optString("status") == "completed" }
            .map { row -> Segment(row.getString("actor"), row.getString("text"), row.optJSONArray("source_regions")?.let { a ->
                (0 until a.length()).map { a.getString(it) }
            }.orEmpty()) }
    }

    fun page(role: String, offset: Int): JSONObject {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        store.readPrivateCategories(role)
        val rows = store.dreamArchivePage(role, offset)
        return JSONObject().put("items", JSONArray(rows.take(DREAM_ARCHIVE_PAGE_SIZE).map { card(role, it) }))
            .put("next_offset", if (rows.size > DREAM_ARCHIVE_PAGE_SIZE) offset + DREAM_ARCHIVE_PAGE_SIZE else JSONObject.NULL)
    }

    internal fun openUserBrowse(role: String): DreamArchiveBrowse {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        store.readPrivateCategories(role)
        return DreamArchiveBrowse(role, store.dreamArchiveKeys(role))
    }

    internal suspend fun filterUserBrowse(
        browse: DreamArchiveBrowse, start: Long, end: Long,
    ): DreamArchiveBrowse = withContext(Dispatchers.IO) {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        require(end >= start)
        currentCoroutineContext().ensureActive()
        browse.between(start, end)
    }

    internal fun userBrowsePage(browse: DreamArchiveBrowse, offset: Int): JSONObject {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        val rows = store.dreamArchiveRows(browse.role, browse.keysAt(offset))
        val cards = rows.map { item ->
            val card = card(browse.role, item)
            val firstScene = when (item.getString("storage_kind")) {
                "dream" -> item.optJSONObject("content")?.opt("content") as? String
                "dream_process" -> store.activityRead(browse.role, "dream_step", item.getString("id") + ":0")
                    ?.takeIf { it.optString("status") == "completed" && it.optString("actor") == "environment" }
                    ?.opt("text") as? String
                else -> null
            }
            val line = firstScene?.lineSequence()?.firstOrNull(String::isNotBlank)?.trim()
            if (!line.isNullOrBlank()) {
                val end = line.offsetByCodePoints(0, minOf(line.codePointCount(0, line.length), 76))
                card.put("first_scene", line.take(end) + if (end < line.length) "…" else "")
            }
            card
        }
        return JSONObject().put("items", JSONArray(cards))
            .put("next_offset", browse.nextOffset(offset) ?: JSONObject.NULL)
    }

    fun detail(role: String, kind: String, id: String, offset: Int = 0): JSONObject? {
        require(AssistantScope.callerId() == null) { "完整梦境仅在用户私域页面显示" }
        require(kind in setOf("dream", "dream_process") && offset >= 0)
        store.readPrivateCategories(role)
        val dream = store.activityRead(role, kind, id) ?: return null
        val rest = SubjectLife(context).rest(role)?.getJSONObject("content")
        val now = System.currentTimeMillis()
        val process = kind == "dream_process"
        val completed = if (process) completedEnd(role, dream) else 0
        val records = if (process) processSegments(role, id, offset, 20, completed)
            else segments(role, dream, offset, 20)
        val next = (offset.toLong() + 20).takeIf { process && it < completed }?.toInt()
        return card(role, dream, completed).put("segments", JSONArray(records.map { it.json() }))
            .put("next_segment_offset", next ?: JSONObject.NULL)
            .put("can_resume", kind == "dream_process" && DreamContinuation.canResume(dream, rest, now) &&
                DreamSeries(context).latest(role, dream.getString("rest_session")) == id)
            .put("same_sleep", kind == "dream_process" && DreamContinuation.sameSleep(dream, rest) && !SubjectRestPolicy.due(rest, now))
    }

    private fun card(role: String, row: JSONObject, completed: Int? = null): JSONObject {
        val kind = row.getString("storage_kind")
        val original = row.optJSONObject("content")
        val plan = row.optJSONObject("plan")
        val title = when {
            original != null -> original.getString("title")
            plan != null && plan.has("episode") -> "第" + plan.getInt("episode") + " 场 · " +
                (if (plan.has("continue_from")) "接着上场梦" else "重新抽签")
            else -> "参与式梦"
        }
        val subjectTurns = if (kind == "dream_process") (completed ?: completedEnd(role, row)) / 2 else 0
        return JSONObject().put("id", row.getString("id")).put("kind", kind)
            .put("at", row.optLong("at")).put("status", row.optString("status", "saved"))
            .put("design", row.optJSONObject("design")).put("cross_night", row.opt("cross_night"))
            .put("subject_turns", subjectTurns)
            .put("planned_turns", row.optJSONObject("design")?.optInt("interactions") ?: row.optJSONObject("plan")?.optInt("steps") ?: 0)
            .put("end_reason", row.optString("end_reason")).put("last_error", row.optString("last_error"))
            .put("manual_resume_count", row.optInt("manual_resume_count"))
            .put("next_retry_at", row.optLong("next_retry_at")).put("retry_count", row.optInt("retry_count"))
            .put("content", JSONObject().put("title", title))
    }
}
