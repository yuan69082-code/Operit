package com.ai.assistance.operit.ui.features.settings.screens

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal data class DreamArchiveDayBounds(val startInclusive: Long, val endExclusive: Long)

internal fun dreamArchiveDayBounds(day: LocalDate, zone: ZoneId) = DreamArchiveDayBounds(
    day.atStartOfDay(zone).toInstant().toEpochMilli(),
    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
)

internal fun dreamNextSegmentOffset(value: Any?, current: Int): Int? =
    (value as? Number)?.let { offset ->
        offset.toInt().takeIf { it > current && offset.toDouble() == it.toDouble() }
    }

internal fun dreamArchiveStatus(kind: String, status: String, endReason: String = ""): String? = when (kind) {
    "dream" -> if (status == "saved") "已留存" else null
    "dream_process" -> when (status) {
        "running" -> "梦境进行中"
        "resume_claimed" -> "等待执行"
        "resume_authorized" -> "续梦已安排"
        "completed", "ended" -> if (endReason == "startled_awake") "惊醒" else "已结束"
        "interrupted" -> if (endReason == "startled_awake") "惊醒" else "已中断"
        "failed", "refused", "invalid_response" -> "未完成"
        else -> null
    }
    else -> null
}

internal fun dreamWindowExcerpt(kind: String, segments: JSONArray?): String? {
    val sceneActor = when (kind) {
        "dream" -> "dream"
        "dream_process" -> "environment"
        else -> return null
    }
    if (segments == null) return null
    return (0 until segments.length()).firstNotNullOfOrNull { index ->
        val segment = segments.optJSONObject(index) ?: return@firstNotNullOfOrNull null
        if (segment.optString("actor") != sceneActor) null
        else dreamSceneExcerpt(segment.opt("text"))
    }
}

internal fun dreamSceneExcerpt(value: Any?): String? = (value as? String)
    ?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.let { text ->
        val end = text.offsetByCodePoints(0, minOf(text.codePointCount(0, text.length), 76))
        if (end < text.length) text.take(end) + "…" else text
    }

internal data class DreamWakingExcerpt(val text: String, val citedVersions: List<Long>)

internal data class DreamWakingNote(val id: String, val at: Long, val excerpt: DreamWakingExcerpt)

internal data class DreamWakingPage(val notes: List<DreamWakingNote>, val nextOffset: Int?)

internal data class DreamWakingBrowse(
    val pages: List<List<DreamWakingNote>> = emptyList(),
    val pageIndex: Int = 0,
    val nextOffset: Int? = 0,
    val requestOffset: Int? = null,
    val started: Boolean = false,
    val failed: Boolean = false,
    val incomplete: Boolean = false,
) {
    val notes: List<DreamWakingNote> get() = pages.getOrNull(pageIndex).orEmpty()
    val atLastPage: Boolean get() = pageIndex >= pages.lastIndex

    fun requestNext() = copy(requestOffset = nextOffset, started = true, failed = false, incomplete = false)

    fun fail() = copy(pages = emptyList(), pageIndex = 0, requestOffset = null, failed = true)

    fun complete(result: DreamWakingPage): DreamWakingBrowse {
        val found = result.notes
        return copy(
            pages = if (found.isEmpty()) pages else pages + listOf(found),
            pageIndex = if (found.isEmpty()) pageIndex else pages.size,
            nextOffset = result.nextOffset,
            requestOffset = null,
            incomplete = found.isEmpty() && result.nextOffset != null,
        )
    }
}

internal fun archivedDreamWakingPage(page: JSONObject, role: String, kind: String, id: String): DreamWakingPage {
    val rows = page.getJSONArray("items")
    val notes = (0 until rows.length()).mapNotNull { index ->
        val note = rows.getJSONObject(index)
        val noteId = note.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        archivedDreamWakingExcerpt(note, role, kind, id)?.let { DreamWakingNote(noteId, note.optLong("at"), it) }
    }
    return DreamWakingPage(notes, (page.opt("next_offset") as? Number)?.toInt())
}

/** Search a bounded batch of source pages, preserving an explicit continuation for longer archives. */
internal suspend fun searchDreamWakingNotes(
    start: Int,
    seen: Set<String>,
    load: (Int) -> DreamWakingPage,
): DreamWakingPage {
    var offset = start
    repeat(12) {
        currentCoroutineContext().ensureActive()
        val source = load(offset)
        val next = source.nextOffset
        check(next == null || next > offset)
        val notes = source.notes.filterNot { it.id in seen }
        if (notes.isNotEmpty() || next == null) return DreamWakingPage(notes, next)
        offset = next
    }
    return DreamWakingPage(emptyList(), offset)
}

/** Only the existing user-facing waking note can supply an excerpt beside this dream. */
internal fun archivedDreamWakingExcerpt(note: JSONObject, role: String, kind: String, id: String): DreamWakingExcerpt? {
    if (kind !in setOf("dream", "dream_process") || role.isBlank() || id.isBlank() ||
        note.optString("owner") != role || note.optString("storage_kind") != "waking_note" ||
        note.optString("kind") != "waking" || note.optString("visibility") != "user_visible_private_domain" ||
        note.optBoolean("withdrawn") || note.optBoolean("private_original_omitted")) return null
    val origins = note.optJSONArray("origins") ?: return null
    val versions = buildSet {
        for (index in 0 until origins.length()) {
            val origin = origins.optJSONObject(index) ?: continue
            if (origin.optString("owner") != role || origin.optString("kind") != kind ||
                origin.optString("id") != id) continue
            val version = origin.opt("version") as? Number ?: continue
            if (version.toLong() > 0 && version.toDouble() == version.toLong().toDouble()) add(version.toLong())
        }
    }
    if (versions.isEmpty()) return null
    val content = note.optJSONObject("content") ?: return null
    if (content.optString("origin") != "explicit_model_display_note") return null
    val text = (content.opt("text") as? String)?.takeIf(String::isNotBlank) ?: return null
    return DreamWakingExcerpt(text, versions.sorted())
}
