package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val draftStates = linkedMapOf(
    "pending" to "待整理", "deferred" to "暂缓整理", "published" to "已入库",
    "linked" to "已关联记忆", "discarded" to "不入库"
)
internal val threadStates = linkedMapOf("open" to "继续中", "waiting" to "等待回应", "ready" to "待收尾")
internal val migrationStates = mapOf(
    "staging" to "读取中", "ready" to "待确认归属", "paused" to "已暂停", "importing" to "搬运中",
    "failed" to "读取失败", "done" to "搬运完成", "in_previous_batch" to "仍在原批次",
    "already_imported" to "此前已迁入", "empty" to "没有可搬运的记录"
)

internal fun poolBackupState(state: String) = when (state) {
    "exporting" -> "正在导出"
    "exported_verified" -> "本机备份文件和清单已校验"
    "expired_copy" -> "旧副本已清理"
    "failed" -> "备份或检查失败"
    "validating" -> "正在验证"
    "verified" -> "已核对文件和引用，尚未恢复"
    "restoring" -> "正在恢复"
    "restored" -> "已恢复"
    "restore_failed" -> "恢复失败"
    else -> "状态待核对"
}

internal fun poolAuthor(author: String) = when (author) {
    "user" -> "用户发言"
    "group_user" -> "群聊中选取的用户发言"
    "ai", "assistant" -> "AI 回复"
    "legacy_record" -> "旧导入记录"
    "tool_result" -> "工具回执"
    else -> "来源待核对"
}

private val minute = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
internal fun poolStamp(at: Long, zone: ZoneId, dateOnly: Boolean = false): String {
    if (at == 0L) return "日期未留存"
    val date = Instant.ofEpochMilli(at).atZone(zone)
    return if (dateOnly) date.toLocalDate().toString() else "${date.toLocalDate()} · ${date.format(minute)}"
}

internal fun poolDraft(row: JSONObject, zone: ZoneId): DailyPoolCard {
    val payload = JSONObject(row.getString("payload"))
    val sources = payload.poolArray("evidence")
    val labels = sources.map { poolAuthor(it.optString("author")) }.distinct().joinToString("、")
    val first = sources.singleOrNull()
    val time = if (first != null && first.optString("author") != "legacy_record" && first.optLong("at") != 0L) {
        val sourceTime = Instant.ofEpochMilli(first.getLong("at")).atZone(zone)
        if (sourceTime.toLocalDate().toString() == row.getString("day")) " · ${sourceTime.format(minute)}"
        else " · 来源于 ${poolStamp(first.getLong("at"), zone)}"
    } else ""
    return DailyPoolCard(
        row.getString("id"), row.getString("day"), payload.getString("title"), payload.getString("text"),
        draftStates[row.getString("state")] ?: "状态待核对", labels + time, row.poolResult()?.optString("reason").orEmpty(),
        if (payload.optString("kind") == "interpretation") "AI 的理解" else "AI 整理"
    )
}

internal fun poolThread(row: JSONObject): DailyPoolCard {
    val data = JSONObject(row.getString("payload"))
    val kind = if (data.getString("kind") == "conversation") "话题待续" else "事情待核对"
    val horizon = if (data.getString("horizon") == "short") "短期" else "长期"
    return DailyPoolCard(
        row.getString("id"), "核对日 ${row.getString("review_date")}", data.getString("title"), data.getString("summary"),
        if (row.getString("state") == "closed") "已收尾" else threadStates.getValue(row.getString("state")),
        "$kind · $horizon", data.optString("reason")
    )
}

internal fun poolFailure(row: JSONObject, zone: ZoneId): DailyPoolCard {
    val batch = row.getString("kind") == "batch"
    val blocked = row.getString("state") == "blocked"
    val retry = row.getLong("retry_at")
    return DailyPoolCard(
        "${row.getString("kind")}:${row.getString("id")}", row.getString("day"),
        if (batch) "收集原文时中断" else "当日整理未完成",
        if (blocked) "已暂停自动重试，原因见详情。" else if (retry > 0L)
            "最早可在 ${poolStamp(retry, zone)} 重试。" else "等待重新核对。",
        if (blocked) "已暂停" else "待重试", "已尝试 ${row.getInt("attempts")} 次"
    )
}

internal fun poolJob(row: JSONObject, zone: ZoneId): DailyPoolCard {
    val source = row.getString("source")
    val state = row.getString("state")
    val failed = row.getInt("failed")
    val progress = if (row.getInt("total") > 0) "当前批次已搬运 ${row.getInt("completed")} / ${row.getInt("total")} 条" else "当前批次没有记录"
    return DailyPoolCard(
        row.getString("id"), poolStamp(row.getLong("created"), zone),
        if (source.startsWith("ob:")) "OB 旧档案 · ${source.removePrefix("ob:")}" else "旧本地记忆库",
        if (state == "failed") "读取中断，可使用同一来源重新读取。" else row.optString("error"),
        if (state == "importing" && failed > 0) "搬运遇到问题" else migrationStates[state] ?: "待核对",
        progress + if (failed > 0) " · $failed 条异常" else ""
    )
}

internal fun poolItem(row: JSONObject, zone: ZoneId): DailyPoolCard {
    val status = when {
        row.getString("state") == "done" -> "已搬运"
        row.getInt("attempts") >= 3 -> "已停止重试"
        row.getInt("attempts") > 0 -> "等待重试"
        row.getInt("position") > 0 -> "已搬运一部分"
        else -> "待搬运"
    }
    val title = row.getString("title")
    return DailyPoolCard(
        row.getString("id"), poolStamp(row.getLong("at"), zone, dateOnly = true),
        if (title.isBlank() || title == row.getString("origin")) "未命名的旧记录" else title,
        row.getString("excerpt"), status, "旧导入记录"
    )
}

internal fun poolCurrentChat(source: JSONObject): Boolean {
    val chat = source.opt("chat") as? String ?: return false
    return chat.isNotBlank() && chat == source.opt("current_private_chat")
}

internal fun poolSourceLabel(source: JSONObject, quoted: Boolean): String {
    val author = source.getString("author")
    return when {
        author == "user" && quoted && poolCurrentChat(source) -> "存档中的用户原话"
        author == "user" -> "存档发言"
        else -> poolAuthor(author)
    }
}

internal fun poolQuoteMatches(source: JSONObject, evidence: JSONObject): Boolean {
    val quote = evidence.opt("quote") as? String ?: return false
    val position = evidence.opt("start") as? Number ?: return false
    val start = position.toInt()
    val raw = source.getString("text")
    // Offsets are UTF-16. A matching half of an emoji is not a complete quote.
    if (quote.isBlank() || quote.first().isLowSurrogate() || quote.last().isHighSurrogate() ||
        position.toDouble() != start.toDouble() || start < 0 || start > raw.length - quote.length) return false
    if (source.has("at") && evidence.has("at") && source.getLong("at") != evidence.optLong("at")) return false
    return source.getString("id") == evidence.opt("source") &&
        source.getString("author") == evidence.opt("author") && raw.regionMatches(start, quote, 0, quote.length)
}
