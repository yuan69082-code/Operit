package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONArray
import org.json.JSONObject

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
        else (segment.opt("text") as? String)?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
    }?.let { text ->
        val end = text.offsetByCodePoints(0, minOf(text.codePointCount(0, text.length), 76))
        if (end < text.length) text.take(end) + "…" else text
    }
}

internal data class DreamWakingExcerpt(val text: String, val citedVersions: List<Long>)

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
