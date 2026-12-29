package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** Only the host produces these coordinates. They add no new read rights and never contain prose.
 * The existing owner/kind/id/version tuple remains the identity on both ends of the recall index. */
internal data class LifeOrigin private constructor(
    val owner: String, val kind: String, val id: String, val version: Long,
    val chat: String, val container: String, val variant: Int, val start: Int,
    private val count: Int, private val digest: String, private val author: String,
    val sourceAt: Long, val sourceChat: String
) {
    companion object {
        private fun JSONObject.text(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
        private fun JSONObject.number(key: String): Long? {
            val n = opt(key) as? Number ?: return null
            return n.toLong().takeIf { it >= 0 && n.toDouble() == it.toDouble() }
        }
        private fun JSONObject.index(key: String) = number(key)?.takeIf { it <= Int.MAX_VALUE }?.toInt()

        /** A short quote can start deep inside a message. SQLite counts code points, not UTF-16 units. */
        fun attach(pointer: JSONObject, source: JSONObject, loc: JSONObject, chat: String) {
            val route = JSONObject().put("chat", chat)
            when (pointer.getString("kind")) {
                "message", "study_reply", "study_note" -> {
                    val text = source.text("text") ?: return
                    val author = source.text("author") ?: return
                    if (pointer.getString("kind") == "message") {
                        if (source.text("type") != "saved_chat_excerpt" || loc.text("chat_id") != chat) return
                        if (loc.opt("assistant_message") == true && author != "user") route.put("assistant_message", true)
                        route.put("variant", loc.index("variant") ?: return).put("start", loc.index("start") ?: return)
                    } else {
                        if (source.text("type") != "saved_" + pointer.getString("kind")) return
                        route.put("book", loc.text("book") ?: return)
                    }
                    route.put("author", author).put("count", text.codePointCount(0, text.length))
                        .put("digest", InnerStructure.hash(text))
                    pointer.put("source_at", pointer.getLong("version"))
                }
                "memory" -> when (loc.text("tool")) {
                    "companion_memory" -> route.put("store", "daily")
                    "get_memory_by_title" -> route.put("store", InnerStructure.hash(loc.text("profile") ?: return))
                    else -> return
                }
                "activity_part" -> {
                    // The citation can be made in another private window of the same assistant.
                    // Keep the viewer and the actual activity's source as separate coordinates.
                    route.put("activity_id", loc.text("activity_id") ?: return)
                    if (source.has("source_chat")) route.put("source_chat", source.text("source_chat") ?: return)
                }
                else -> return
            }
            pointer.put("route", route)
        }

        /** A frame timestamp is not a message timestamp. Use only the exact contact marked by prepare.
         * Messages can share a millisecond, and contact detail is only a 240-character preview. */
        fun attachInput(pointer: JSONObject, binding: JSONObject, events: JSONArray, chat: String) {
            val owner = pointer.text("owner") ?: return
            val id = pointer.text("id") ?: return
            fun event(key: String) = (0 until events.length()).asSequence().mapNotNull { events.optJSONObject(it) }
                .singleOrNull { it.text("id") == key }?.takeIf { it.text("chat") == chat &&
                    it.text("source_chat") == chat && it.text("recipient") == owner && it.text("source") == "user_message" }
            val input = event(id) ?: return
            if (InnerStructure.hash(input) != binding.text("hash")) return
            val contact = if (id.startsWith("input:")) {
                val at = input.number("message_source_at") ?: return
                event("message:$chat:user:$at") ?: return
            } else input
            val at = contact.number("contact_at")?.takeIf { it > 0 } ?: return
            val detail = contact.text("detail") ?: return
            if (contact.text("id") != "message:$chat:user:$at" || contact.text("author") != "user" ||
                input.text("detail") != detail) return
            val digest = if (detail.length < 240) InnerStructure.hash(detail)
                else contact.text("contact_digest")?.takeIf { it.length == 64 } ?: return
            pointer.put("source_at", at).put("route", JSONObject().put("chat", chat).put("digest", digest))
        }

        fun read(role: String, pointer: JSONObject): LifeOrigin? {
            if (role.isBlank() || pointer.text("owner") != role || pointer.optBoolean("private_original_omitted")) return null
            val kind = pointer.text("kind") ?: return null
            val id = pointer.text("id") ?: return null
            val version = pointer.number("version")?.takeIf { it > 0 } ?: return null
            val route = pointer.optJSONObject("route") ?: return null
            val chat = route.text("chat") ?: return null
            // Legacy links without a source can only match their own window. Do not
            // search other windows or infer a source from the selected assistant.
            val sourceChat = if (kind == "activity_part" && route.has("source_chat"))
                route.text("source_chat") ?: return null else chat
            val sourceAt = pointer.number("source_at") ?: 0
            val container = when (kind) {
                "event" -> chat.takeIf { version == 1L && sourceAt > 0 && route.text("digest")?.length == 64 &&
                    (id.startsWith("input:") || id == "message:$chat:user:$sourceAt") } ?: return null
                // persistWakeMessage reserves a negative primary key for an explicit contact.
                "message" -> chat.takeIf {
                    id.toLongOrNull()?.takeIf { key -> key > 0L ||
                        (key < 0L && key != Long.MIN_VALUE && route.text("author") != "user" &&
                            (route.text("author") == role || route.opt("assistant_message") == true)) }?.toString() == id
                } ?: return null
                "study_note", "study_reply" -> route.text("book") ?: return null
                "activity_part" -> route.text("activity_id")?.takeIf { id.startsWith("$it:") } ?: return null
                "memory" -> route.text("store")?.takeIf { version <= Int.MAX_VALUE && (it == "daily" || it.length == 64) } ?: return null
                else -> return null
            }
            val quoted = kind == "message" || kind == "study_reply" || kind == "study_note"
            if (quoted && (pointer.number("source_at") != version || route.text("digest")?.length != 64 ||
                    route.text("author") == null || (route.index("count") ?: 0) !in 1..1200)) return null
            if (kind == "message" && (route.index("start") == null || route.index("variant") == null)) return null
            return LifeOrigin(role, kind, id, version, chat, container, route.optInt("variant"), route.optInt("start"),
                route.optInt("count"), route.optString("digest"), route.optString("author"), sourceAt, sourceChat)
        }
    }

    private fun row(at: Long, text: String, label: String): JSONObject = PrivateStateView.project(JSONObject()
        .put("id", id).put("version", version).put("owner", owner).put("source_chat", sourceChat).put("parent", "private")
        .put("storage_kind", kind).put("at", at)
        .put("content", JSONObject().put("text", text).put("notice", label)))

    fun message(actualChat: String, actualId: Long, at: Long, selected: Int, offset: Int,
                sender: String, fragment: String): JSONObject? {
        if (kind != "message" || actualChat != chat || actualId.toString() != id || selected != variant ||
            offset != start || at != version || fragment.codePointCount(0, fragment.length) < count) return null
        // Legacy excerpts copied the current owner into the author field. The
        // quoted span can still be checked, but that field cannot prove authorship.
        if (sender != author && !(sender == "unknown" && author == owner && author != "user")) return null
        val quoted = fragment.substring(0, fragment.offsetByCodePoints(0, count))
        if (InnerStructure.hash(quoted) != digest) return null
        // A variant can share the same prefix or have been edited after it. Only the cited span is verified.
        val source = when (sender) {
            "unknown" -> "原作者未核实。"
            "user", owner -> ""
            else -> "这段话由原会话中的另一位助手发出。"
        }
        return row(at, quoted, source + "来自原对话中核对过的片段，未引用的部分不在这里显示。")
            .also { it.getJSONObject("content").put("author", sender) }
    }

    fun input(spokenAtTime: Sequence<String>): JSONObject? {
        if (kind != "event") return null
        val spoken = spokenAtTime.singleOrNull { it.isNotBlank() && InnerStructure.hash(it) == digest } ?: return null
        return row(sourceAt, spoken, "已核对这次输入的可见原话。没有包含自动附加的材料。")
    }

    fun study(book: JSONObject): JSONObject? {
        if (kind !in setOf("study_note", "study_reply") || book.text("id") != container) return null
        val notes = book.optJSONArray("notes") ?: return null
        val note = (0 until notes.length()).mapNotNull { notes.optJSONObject(it) }.singleOrNull { it.text("id") == id } ?: return null
        val text = note.text("text") ?: return null
        if (note.text("author") != author || note.number("at") != version || note.optBoolean("withdrawn") ||
            count !in 1..800 || text.codePointCount(0, text.length) < count) return null
        // Old excerpts used UTF-16 limits. Verify the exact recorded span, including
        // valid older excerpts that contained fewer than 800 Unicode code points.
        val excerpt = text.substring(0, text.offsetByCodePoints(0, count))
        if (InnerStructure.hash(excerpt) != digest) return null
        val name = if (note.text("reply_to") == null) "书房留言" else "书房回信"
        val label = if (excerpt.length == text.length) name else "${name}节选，全文可在书房查看"
        return row(version, excerpt, "$label · " + book.optString("title")).put("book", container)
            .apply { if (!note.isNull("version")) put("chapter_version", note.getString("version")) }
    }

    fun activity(part: JSONObject, parent: JSONObject): JSONObject? {
        if (kind != "activity_part" || parent.text("id") != container || parent.text("parent") != "private" ||
            part.text("id") != id || part.text("parent") != container || part.text("activity_id") != container ||
            part.number("version") != version || part.text("storage_kind") != "activity_part" ||
            listOf(part, parent).any { it.text("owner") != owner || it.text("source_chat") != sourceChat || it.optBoolean("withdrawn") }) return null
        val content = part.optJSONObject("content") ?: return null
        val label = when (part.text("kind")) {
            "waking" -> "醒后随记。关联的是醒来时收到的梦境材料，不表示现实中发生过。"
            "note" -> "活动随记"
            "message" -> "本次保存的表达，不表示对方已读。"
            else -> return null
        }
        return row(part.number("at") ?: return null, content.text("text") ?: return null, label).put("activity_id", container)
    }

    fun memory(uuid: String, revision: Int, at: Long, text: String, historical: Boolean): JSONObject? {
        if (kind != "memory" || uuid != id || revision.toLong() != version) return null
        return row(at, text, if (historical) "引用的是历史版本，后续可能已有修订。" else "当时引用的记忆版本。")
    }
}
