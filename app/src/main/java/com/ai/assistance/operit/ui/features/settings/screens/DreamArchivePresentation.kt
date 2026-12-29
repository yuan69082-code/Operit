package com.ai.assistance.operit.ui.features.settings.screens

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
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

internal fun dreamTextChunks(text: String, size: Int = 2500): List<String> {
    require(size >= 2)
    return buildList {
        var start = 0
        while (start < text.length) {
            var end = start + minOf(size, text.length - start)
            if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            add(text.substring(start, end))
            start = end
        }
    }
}

internal data class DreamWakingExcerpt(val text: String, val citedVersions: List<Long>)

internal data class DreamWakingNote(val id: String, val at: Long, val excerpt: DreamWakingExcerpt)

internal data class DreamWakingPage(val notes: List<DreamWakingNote>, val nextOffset: Int?, val sourceOffset: Int? = null)

internal sealed interface DreamWakingRequest {
    val offset: Int

    data class Search(override val offset: Int) : DreamWakingRequest
    data class Show(override val offset: Int) : DreamWakingRequest
}

internal data class DreamWakingBrowse(
    val pages: List<Int> = emptyList(),
    val pageIndex: Int = 0,
    val notes: List<DreamWakingNote> = emptyList(),
    val nextOffset: Int? = 0,
    val request: DreamWakingRequest? = DreamWakingRequest.Search(0),
    val retry: DreamWakingRequest? = null,
    val incomplete: Boolean = false,
) {
    val atLastPage: Boolean get() = pageIndex >= pages.lastIndex

    fun requestNext() = copy(notes = emptyList(), request = nextOffset?.let { DreamWakingRequest.Search(it) }, retry = null)

    fun requestPage(index: Int) = copy(pageIndex = index, notes = emptyList(),
        request = DreamWakingRequest.Show(pages[index]), retry = null)

    fun revalidate(): DreamWakingBrowse {
        val currentPage = pages.getOrNull(pageIndex)
        val currentRequest = if (currentPage != null) DreamWakingRequest.Show(currentPage)
            else retry ?: DreamWakingRequest.Search(0)
        return copy(notes = emptyList(), request = currentRequest)
    }

    fun retryRequest() = copy(notes = emptyList(), request = retry, retry = null)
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
internal suspend fun searchDreamWakingNotes(start: Int, load: (Int) -> DreamWakingPage): DreamWakingPage {
    var offset = start
    repeat(12) {
        currentCoroutineContext().ensureActive()
        val source = load(offset)
        val next = source.nextOffset
        check(next == null || next > offset)
        if (source.notes.isNotEmpty()) return source.copy(sourceOffset = offset)
        if (next == null) return source
        offset = next
    }
    return DreamWakingPage(emptyList(), offset)
}

private suspend fun <T> wakingRead(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal suspend fun readDreamWakingBrowse(browse: DreamWakingBrowse, load: (Int) -> DreamWakingPage): DreamWakingBrowse {
    return when (val request = requireNotNull(browse.request)) {
        is DreamWakingRequest.Show -> {
            val checked = wakingRead { load(request.offset) }
            browse.copy(notes = checked.getOrNull()?.notes.orEmpty(), request = null,
                retry = if (checked.isFailure) request else browse.retry?.takeUnless { it == request })
        }
        is DreamWakingRequest.Search -> {
            val found = wakingRead { searchDreamWakingNotes(request.offset, load) }.getOrNull()
            val matchOffset = found?.sourceOffset
            if (matchOffset != null) {
                browse.copy(pages = browse.pages + matchOffset, pageIndex = browse.pages.size, notes = found.notes,
                    nextOffset = found.nextOffset, request = null, retry = null, incomplete = false)
            } else {
                // The search and the previously displayed page are independent reads.
                val current = browse.pages.getOrNull(browse.pageIndex)
                val checked = current?.let { wakingRead { load(it) } }
                browse.copy(
                    notes = checked?.getOrNull()?.notes.orEmpty(),
                    nextOffset = if (found == null) browse.nextOffset else found.nextOffset,
                    request = null,
                    retry = when {
                        found == null -> request
                        current != null && checked?.isFailure == true -> DreamWakingRequest.Show(current)
                        else -> null
                    },
                    incomplete = found?.nextOffset != null,
                )
            }
        }
    }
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
