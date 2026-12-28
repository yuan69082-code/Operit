package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chronology.CalendarYears
import org.json.JSONArray
import org.json.JSONObject

internal enum class SurpriseSide { USER, ASSISTANT }

/** Host-generated envelope metadata. Never build the notice from a tool's private text. */
internal data class SurpriseNotice(
    val id: String, val stage: String, val label: String, val at: Long, val end: Long = 0L
) {
    val appointment get() = stage == "reserved"
    val key get() = if (appointment) "$id-$at-$end" else "$id-$stage"
}

/** One role's private document. Every operation, including direct ID lookups, uses the same
 * viewer-specific envelope. Only explicitly projected fields can leave this class. */
internal class SurpriseMailbox(
    private val data: JSONObject,
    private val side: SurpriseSide,
    private val now: Long,
    private val role: String? = null
) {
    private val items get() = if (data.has("items")) data.getJSONArray("items") else JSONArray()
    private val newestFirst get() = (items.length() - 1 downTo 0).asSequence().map { Envelope(it) }

    private inner class Envelope(val index: Int) {
        val row = items.getJSONObject(index)
        val id = row.getString("id")
        val kind = row.getString("kind")
        val own = row.getString("creator") == side.name
        val self = row.getBoolean("self")
        val parts = row.getJSONArray("parts")
        val opened = row.optBoolean("opened_$side")
        val anyOpened = row.optBoolean("opened_USER") || row.optBoolean("opened_ASSISTANT")
        val due = now >= row.optLong("at") || anyOpened
        val disposition = if (kind == "letter" && role != null) LetterDisposition(role, row) else null
        val visible = if (disposition != null) disposition.visible(side, now) else own || when {
            self || kind == "draft" -> false
            kind == "egg" -> row.has("fired_at")
            row.optBoolean("secret") -> due
            else -> true
        }
        val senderOnly = own && !self && (kind == "letter" || kind == "egg")
        val state get() = when {
            kind == "draft" -> "draft"
            opened || (senderOnly && anyOpened) -> "opened"
            senderOnly && (!due || (kind == "egg" && !row.has("fired_at"))) -> "locked"
            senderOnly -> "sent"
            kind == "question" && parts.length() == 0 -> "waiting"
            !due -> "locked"
            else -> "ready"
        }
        val canContribute get() = (kind == "question" && !own && parts.length() == 0) ||
            (kind == "capsule" && !due)
        val awaitingContribution get() = !own && canContribute && (0 until parts.length()).none { mine(it) }
        val canCancel get() = own && !anyOpened && !LetterDisposition.isCollected(row) && (0 until parts.length()).all { mine(it) }

        fun mine(i: Int) = parts.getJSONObject(i).getString("by") == side.name

        fun view(summary: Boolean = false): JSONObject {
            val result = JSONObject().put("id", id).put("kind", kind).put("own", own).put("self", self)
                .put("state", state).put("created_at", row.getLong("created_at"))
                .put("can_open", state == "ready").put("can_contribute", canContribute)
                .put("can_cancel", canCancel)
            disposition?.project(side, now, result)
            if (row.has("at")) result.put("at", row.getLong("at"))
            if (own && kind == "letter") result.put("secret", row.getBoolean("secret"))
            val showContent = opened || (own && !self)
            if (showContent || kind == "question") result.put("title", LetterYears.text(row, side, "title"))
            if (summary) return result

            if (showContent) {
                for (field in contentFields) {
                    if (row.has(field)) result.put(field, LetterYears.text(row, side, field))
                }
            }
            // An existing reply stays readable. A withdrawn or discarded parent is never
            // accessible through the reply, even if a stale client still knows its id.
            if (result.has("reply_to") && !hasVisibleParent(result.getString("reply_to"))) {
                result.remove("reply_to")
                result.put("reply_unavailable", true)
            }
            if (kind == "capsule" || kind == "question") {
                val shown = JSONArray()
                for (i in 0 until parts.length()) {
                    val mine = mine(i)
                    if (!opened && (!mine || self)) continue
                    val part = parts.getJSONObject(i)
                    val entry = JSONObject().put("mine", mine).put("body", part.getString("body"))
                    if (part.has("media")) entry.put("media", part.getString("media"))
                    shown.put(entry)
                }
                result.put("parts", shown)
            }
            return result
        }
    }

    private fun hasVisibleParent(id: String) = newestFirst.any { it.id == id && it.visible }

    private fun lookup(id: String): Envelope {
        require(id.isNotBlank()) { "请指定要操作的信件。" }
        return newestFirst.singleOrNull { it.id == id }?.takeIf { it.visible } ?: error("找不到这封信。")
    }

    fun execute(action: String, details: JSONObject, newId: String? = null): JSONObject {
        details.validateFields(action)
        if (action == "list") return list(details)
        if (action == "create") {
            val row = compose(details, requireNotNull(newId), null)
            data.put("items", items.put(row))
            return Envelope(items.length() - 1).view()
        }
        val item = lookup(details.optString("id"))
        when (action) {
            "get" -> return item.view()
            "collect", "uncollect", "discard", "delete" -> {
                val letter = checkNotNull(item.disposition) { "此操作仅适用于当前角色的信件。" }
                val receipt = letter.apply(side, now, action, item.id, details.optString("expected_version"))
                if (LetterDisposition.isDeleted(item.row)) LetterDisposition.retire(data, item.index)
                return receipt
            }
            "open" -> {
                if (item.opened) return item.view()
                check(item.state == "ready") { "现在还不能拆开。" }
                item.row.put("opened_$side", true)
            }
            "contribute" -> {
                check(item.canContribute) { "现在不能再添加内容。" }
                item.parts.put(content(details, item.kind).put("by", side.name)
                    .put("part_id", java.util.UUID.randomUUID().toString()))
            }
            "edit", "send" -> {
                check(item.own && item.kind == "draft") { "只能修改或寄出自己的草稿。" }
                val fields = JSONObject()
                for (name in draftFields) {
                    if (item.row.has(name)) fields.put(name, item.row.get(name))
                }
                // Do not strand an existing reply draft after removal of the original.
                // Newly supplied references still pass the normal compose checks.
                if (fields.has("reply_to") && !hasVisibleParent(fields.getString("reply_to"))) {
                    fields.remove("reply_to")
                }
                details.keys().forEach { name -> fields.put(name, details.get(name)) }
                if (action == "edit") fields.put("kind", "draft")
                else require(fields.optString("kind") != "draft") { "请选择寄出方式。" }
                val row = compose(fields, item.id, if (action == "edit") item.row.getLong("created_at") else null)
                if (action == "send") {
                    // Keep the public draft ID for existing replies. Offline sends of that
                    // draft are separate deliveries, even at the same millisecond.
                    row.put("delivery_id", java.util.UUID.randomUUID().toString())
                    if (row.getString("kind") == "letter")
                        row.put("draft_source", LetterDisposition.draftFingerprint(item.row))
                    items.remove(item.index)
                    items.put(row)
                    return Envelope(items.length() - 1).view()
                }
                items.put(item.index, row)
            }
            "cancel" -> {
                check(item.canCancel) { "只能撤回自己寄出、尚未拆开且对方未参与的信件。" }
                items.remove(item.index)
                // Keep only the opaque id so an offline draft or letter cannot reappear.
                data.put("withdrawn", (data.optJSONArray("withdrawn") ?: JSONArray()).put(item.id))
                return JSONObject().put("id", item.id).put("cancelled", true)
            }
        }
        return Envelope(item.index).view()
    }

    private fun compose(fields: JSONObject, id: String, created: Long?): JSONObject {
        val kind = fields.optString("kind")
        require(kind in kinds) { "请选择信件、胶囊、同题、彩蛋或草稿。" }
        val calendar = CalendarYears.Context(CalendarYears.Source.PROSE)
        val rawTitle = fields.optString("title").trim()
        val title = if (kind == "letter") CalendarYears.forSave(rawTitle, calendar) else rawTitle
        val signature = fields.optString("signature").trim()
        val paper = fields.optString("stationery", "cream")
        val at = fields.optLong("at")
        val self = fields.optBoolean("self")
        val secret = fields.optBoolean("secret")
        val trigger = fields.optString("trigger")
        val key = fields.optString("key").trim()
        val reply = fields.optString("reply_to")
        require(title.length <= 240 && signature.length <= 120) { "标题最多 240 字，署名最多 120 字。" }
        require(kind != "question" || title.isNotBlank()) { "请写下要一起回答的问题。" }
        require(paper in stationery) { "请选择有效的信纸。" }
        require(at == 0L || (at > now && kind in timedKinds)) { "请为信件、胶囊或同题选择将来的时间。" }
        require(kind != "capsule" || at > now) { "请设置将来打开胶囊的时间。" }
        require(!self || (kind in selfKinds && at > now)) { "给未来自己的信或胶囊需要设置时间。" }
        require(!secret || (kind == "letter" && at > now)) { "隐藏投递需要设置将来的送信时间。" }
        if (kind == "egg") validateTrigger(trigger, key)
        else require(trigger.isEmpty() && key.isEmpty()) { "只有彩蛋可以设置触发条件。" }
        if (reply.isNotEmpty()) {
            val previous = lookup(reply)
            require(!previous.own && previous.opened && !self) { "只能回复已拆开的来信。" }
        }

        val row = content(fields, kind).put("id", id).put("kind", kind).put("creator", side.name)
            .put("created_at", created ?: now).put("self", self).put("secret", secret)
            .put("title", title).put("signature", signature).put("stationery", paper)
            .put("parts", JSONArray())
        if (at > 0) row.put("at", at)
        if (kind == "egg") row.put("trigger", trigger).put("key", key)
        if (reply.isNotEmpty()) row.put("reply_to", reply)
        return row
    }

    private fun content(fields: JSONObject, kind: String): JSONObject {
        // Sending an old draft is not evidence that its relative dates refer to today.
        val original = fields.optString("body")
        val body = if (kind == "letter") CalendarYears.forSave(original,
            CalendarYears.Context(CalendarYears.Source.PROSE)) else original
        val media = fields.optString("media")
        require(body.length <= 12000) { "正文最多 12000 字。" }
        require(media.isEmpty() || uuid.matches(media)) { "附件编号无效。" }
        require(body.isNotBlank() || (media.isNotEmpty() && kind != "question")) {
            if (kind == "question") "请写下自己的答案。" else "请写下内容或添加附件。"
        }
        val result = JSONObject().put("body", body)
        if (media.isNotEmpty()) result.put("media", media)
        return result
    }

    private fun list(fields: JSONObject): JSONObject {
        val offset = fields.optLong("offset")
        val limit = fields.optLong("limit", 20L)
        val folder = fields.optString("folder", "all")
        require(offset in 0L..Int.MAX_VALUE.toLong() && limit in 1L..100L) { "分页起点须非负，每页 1 到 100 项。" }
        require(folder in folders) { "请选择有效的信箱。" }
        val page = newestFirst.filter { item ->
            item.visible && when (folder) {
                "pending" -> item.state == "ready" || item.awaitingContribution
                "draft" -> item.kind == "draft"
                "collected" -> !item.own && item.kind == "letter" && LetterDisposition.isCollected(item.row)
                "inbox" -> !item.own || item.self
                "sent" -> item.own && !item.self && item.kind != "draft"
                else -> true
            }
        }.drop(offset.toInt()).iterator()
        val rows = JSONArray()
        while (rows.length() < limit && page.hasNext()) rows.put(page.next().view(summary = true))
        val result = JSONObject().put("items", rows)
        if (page.hasNext()) result.put("next_offset", offset + rows.length())
        return result
    }

    fun signal(event: String, key: String): Boolean {
        val name = key.trim()
        validateTrigger(event, name)
        var changed = false
        for (item in newestFirst) {
            if (item.kind == "egg" && !item.own && !item.visible &&
                item.row.getString("trigger") == event && item.row.getString("key") == name) {
                item.row.put("fired_at", now)
                changed = true
            }
        }
        return changed
    }

    private fun validateTrigger(event: String, key: String) {
        require(when (event) {
            "wake" -> key.isEmpty()
            "chapter", "milestone" -> key.length in 1..240
            else -> false
        }) { "彩蛋可选下次醒来，或填写 1 到 240 字的章节标题或目标。" }
    }

    /** Derive the next envelope event from the same projection as list/get. No body, title,
     * filename, question, answer or condition is a notification. Only an actual open marks read. */
    internal fun notices(): List<SurpriseNotice> {
        require(side == SurpriseSide.ASSISTANT)
        return newestFirst.mapNotNull { item ->
            if (!item.visible || item.opened || item.senderOnly || item.kind == "draft") return@mapNotNull null
            val additions = (0 until item.parts.length()).count { !item.mine(it) }
            val at = item.row.optLong("at")
            val kind = when (item.kind) {
                "letter" -> if (item.row.has("reply_to")) "回信" else "信件"
                "question" -> "双人盲答"
                "capsule" -> "时间胶囊"
                "egg" -> "彩蛋"
                else -> return@mapNotNull null
            }
            val stage = when {
                item.state == "ready" -> "ready"
                item.self -> return@mapNotNull null
                item.kind == "question" && item.own && additions == 0 -> return@mapNotNull null
                item.kind == "question" && !item.own && !item.canContribute -> return@mapNotNull null
                item.kind == "question" -> if (item.own) "answered" else "answer"
                item.kind == "capsule" && item.own && additions == 0 -> return@mapNotNull null
                item.kind == "capsule" -> "join-$additions"
                else -> "sealed"
            }
            val receipts = item.row.optJSONArray("notify_receipts")
            if (receipts != null && (0 until receipts.length()).any { receipts.optString(it) == stage })
                return@mapNotNull null
            val description = when (stage) {
                "ready" -> "已可拆开"
                "answer" -> "等你作答"
                "answered" -> "对方已交卷，到点可拆"
                "sealed" -> "信封已送达，到点可拆"
                else -> if (additions > 0) "对方有新投入" else "邀请你一起放"
            }
            SurpriseNotice(item.id, stage, (if (item.self) "留给自己的" else "") + kind + "·" + description, at)
        }.toList()
    }

    /** The same id can change from an invitation to a ready item while a reply is streaming.
     * Record only the stage that was actually in that request. */
    internal fun acknowledge(delivered: List<SurpriseNotice>) {
        require(side == SurpriseSide.ASSISTANT)
        val byId = delivered.associateBy { it.id }
        for (item in newestFirst) {
            val notice = byId[item.id] ?: continue
            if (!item.visible || item.senderOnly || item.kind == "draft") continue
            val stages = item.row.optJSONArray("notify_receipts") ?: JSONArray()
            if ((0 until stages.length()).none { stages.optString(it) == notice.stage })
                item.row.put("notify_receipts", stages.put(notice.stage))
        }
    }

    internal fun hasFutureDelivery(): Boolean {
        require(side == SurpriseSide.ASSISTANT)
        return newestFirst.any { !it.senderOnly && (!it.self || it.own) && !it.opened &&
            (it.kind != "letter" || !LetterDisposition.isDiscarded(it.row)) &&
            it.row.optLong("at") > now && it.kind != "draft" && (it.kind != "question" || it.parts.length() > 0) }
    }

    /** The reminder is bounded and never includes the title, trigger, author or any payload. */
    fun hint(): String {
        val counts = linkedMapOf<String, Int>()
        val latest = mutableMapOf<String, String>()
        for (item in newestFirst) {
            if (!item.visible || item.senderOnly) continue
            val label = when {
                item.state == "ready" -> "待拆"
                item.awaitingContribution -> "待参与"
                item.state == "locked" && (!item.own || item.self || !item.canCancel) -> "未到时间"
                else -> continue
            }
            counts[label] = counts.getOrDefault(label, 0) + 1
            latest.getOrPut(label) { item.id }
        }
        return counts.entries.joinToString("，") { (label, count) -> "$label $count 份（最近 id=${latest[label]}）" }
    }

    private fun JSONObject.validateFields(action: String) {
        val allowed = when (action) {
            "list" -> listFields
            "get", "open", "cancel" -> setOf("id")
            "collect", "uncollect", "discard", "delete" -> setOf("id", "expected_version")
            "contribute" -> setOf("id", "body", "media")
            "create" -> createFields
            "edit" -> draftFields + "id"
            "send" -> createFields + "id"
            else -> error("不支持的信箱操作。")
        }
        for (field in keys()) {
            require(field in allowed) { "包含本次操作不支持的参数。" }
            val value = get(field)
            require(when (field) {
                "offset", "limit", "at" -> value is Int || value is Long
                "secret", "self" -> value is Boolean
                else -> value is String
            }) { "信箱参数格式错误。" }
        }
    }

    private companion object {
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val kinds = setOf("letter", "capsule", "question", "egg", "draft")
        val timedKinds = setOf("letter", "capsule", "question")
        val selfKinds = setOf("letter", "capsule")
        val stationery = setOf("cream", "mint", "rose")
        val folders = setOf("all", "inbox", "sent", "draft", "pending", "collected")
        val listFields = setOf("folder", "offset", "limit")
        val draftFields = setOf("title", "body", "signature", "stationery", "media", "reply_to")
        val createFields = draftFields + setOf("kind", "at", "self", "secret", "trigger", "key")
        val contentFields = setOf("body", "signature", "stationery", "media", "reply_to", "trigger", "key")
    }
}
