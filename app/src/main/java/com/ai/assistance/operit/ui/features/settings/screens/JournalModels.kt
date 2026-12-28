package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Applies before presenting a link or its technical metadata, including external origins. */
internal fun visibleJournalOrigin(actor: String, chat: String?, item: JSONObject): Boolean {
    if (actor.isBlank() || item.optString("owner") != actor || item.optBoolean("withdrawn") ||
        item.optBoolean("private_original_omitted") || item.optBoolean("private_material_omitted") ||
        item.optString("parent").startsWith("group:")) return false
    val local = item.optString("local_chat")
    if (local.isNotBlank() && local != chat) return false
    if (!item.has("route")) return true
    val route = item.optJSONObject("route") ?: return false
    return !chat.isNullOrBlank() && route.optString("chat") == chat
}

internal data class JournalKey(val uuid: String, val version: Int) {
    companion object {
        fun fromOrigin(actor: String, item: JSONObject, chat: String? = null): JournalKey? {
            if (item.optString("kind") != "memory" || !visibleJournalOrigin(actor, chat, item)) return null
            // Older receipts have the four identity fields only. A routed reference
            // must never be redirected from a legacy profile or a different chat.
            if (item.has("route") && item.getJSONObject("route").optString("store") != "daily") return null
            val id = (item.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return null
            val number = item.opt("version") as? Number ?: return null
            val version = number.toInt()
            return if (version > 0 && version.toDouble() == number.toDouble()) JournalKey(id, version) else null
        }
    }
}

internal data class JournalEntry(
    val key: JournalKey, val title: String, val body: String, val date: String, val kind: String,
    val state: String, val quote: String = "", val recorded: String = "", val legacy: Boolean = false,
    val archived: Boolean = false, val protected: Boolean = false,
)

internal val journalKinds = mapOf(
    "event" to "经历", "fact" to "记下的事", "interpretation" to "理解", "self_experience" to "自己的体验",
    "commitment" to "约定", "account" to "账目", "topic" to "话题", "person" to "人物",
    "object" to "物件", "place" to "地点",
)
internal val journalStates = mapOf("active" to "未结", "resolved" to "已结", "uncertain" to "待核实")
private val importSuffix = Regex("""〔历史 [0-9a-f]{10}:\d+〕$""")
private val journalDayFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日 · E", Locale.SIMPLIFIED_CHINESE)
internal fun journalDay(at: Long, zone: ZoneId): String = if (at <= 0L) "日期未留存"
    else Instant.ofEpochMilli(at).atZone(zone).format(journalDayFormatter)

internal fun journalTitle(raw: String): String = raw.replace(importSuffix, "").trim().ifBlank { "未命名的记忆" }

internal fun journalText(raw: String): String {
    val header = raw.substringBefore('\n')
    return if (header.startsWith("历史迁入，原编号 ") && header.endsWith("旧记录的陈述，不是今天新发生或新确认的事实。"))
        raw.substringAfter('\n', raw) else raw
}

internal fun journalEntry(item: JSONObject, zone: ZoneId): JournalEntry {
    val at = item.optLong("source_at")
    val title = item.getString("title")
    return JournalEntry(
        JournalKey(item.getString("uuid"), item.getInt("version")), journalTitle(title),
        journalText(item.getString("excerpt")), journalDay(at, zone), item.getString("kind"),
        item.getString("state"), item.optString("verified_quote"), journalDay(item.getLong("recorded_at"), zone),
        item.optBoolean("legacy") || importSuffix.containsMatchIn(title),
        item.optString("retention") == "cold", item.optBoolean("protected")
    )
}

/** ObjectBox revisions and imported history use distinct, existing wire formats.
 * Reject cross-owner or mismatched heads and never fill a missing field from today's text. */
internal fun journalHistoryMemory(actor: String, key: JournalKey, snapshot: JSONObject): JSONObject? {
    val version = snapshot.opt("version") as? Number ?: return null
    if (version.toDouble() != key.version.toDouble() || key.version <= 0) return null
    if (snapshot.has("uuid") && snapshot.optString("uuid") != key.uuid) return null
    if (snapshot.has("actor") && snapshot.opt("actor") != actor) return null
    if (snapshot.has("receipt")) {
        val receipt = snapshot.optJSONObject("receipt") ?: return null
        if (receipt.has("saved") && receipt.opt("saved") != true) return null
        if (receipt.has("actor") && receipt.opt("actor") != actor) return null
        if (receipt.has("uuid") && receipt.opt("uuid") != key.uuid) return null
        if (receipt.has("version") && (receipt.opt("version") as? Number)?.toDouble() != key.version.toDouble()) return null
    }
    val metadata = snapshot.optJSONObject("daily_metadata")
    if (metadata?.has("daily:actor") == true && metadata.optString("daily:actor") != actor) return null
    val restored = snapshot.optJSONObject("memory")
    val title = (restored ?: snapshot).opt("title") as? String ?: return null
    val body = (if (restored != null) restored.opt("text") else snapshot.opt("content")) as? String ?: return null
    if (title.isBlank() || body.isBlank()) return null
    if (restored != null) return restored
    val result = JSONObject().put("title", title).put("text", body)
    for (field in listOf("kind", "layer", "protected", "state", "source_at", "retention")) {
        metadata?.opt("daily:$field")?.let { result.put(field, it) }
    }
    snapshot.opt("importance")?.let { result.put("importance", it) }
    return result
}
