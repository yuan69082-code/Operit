package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** A reference is a pointer to a particular revision, never the text of a memory.
 * Only the host chooses the owner, locator, version and delivery receipt. */
internal object SubjectOrigins {
    private val adopted = setOf("episode", "experience", "direction", "dream_understanding", "decision", "feedback")

    private fun pointer(owner: String, kind: String, id: String, version: Any?): JSONObject? {
        if (owner.isBlank() || kind.isBlank() || id.isBlank() || version !is Number ||
            version.toLong() <= 0 || version.toDouble() != version.toLong().toDouble()) return null
        return JSONObject().put("owner", owner).put("kind", kind).put("id", id).put("version", version)
    }

    fun record(row: JSONObject): JSONObject? = pointer(row.optString("owner"), row.optString("storage_kind"),
        row.optString("id"), row.opt("version"))?.also { pointer ->
            if (row.optString("storage_kind") == "activity_part")
                LifeOrigin.attach(pointer, row, row, row.optString("source_chat"))
        }

    fun origin(source: JSONObject, owner: String, chat: String): JSONObject? {
        if (source.optString("owner") != owner || source.optString("status") != "retrieved" ||
            source.optString("type") in setOf("", "title_index_only", "dream_index", "retrieval_status") ||
            source.optBoolean("index_only") || source.optBoolean("private_material_omitted") ||
            source.has("body_read") && !source.optBoolean("body_read")) return null
        val loc = source.optJSONObject("locator") ?: return null
        if (listOf(source, loc).any { row ->
                row.optString("local_chat") !in setOf("", chat) || row.optString("chat_id") !in setOf("", chat) ||
                    row.has("owner") && row.optString("owner") != owner ||
                    row.optString("parent").startsWith("group:")
            }) return null
        return when (source.getString("type")) {
            "memory_record" -> pointer(owner, "memory", loc.optString("uuid"), loc.opt("revision"))
            "saved_chat_excerpt" -> pointer(owner, "message", loc.optString("message_id"), source.opt("at"))
            "saved_study_note" -> pointer(owner, "study_note", loc.optString("note_id"), source.opt("at"))
            "saved_study_reply" -> pointer(owner, "study_reply", loc.optString("reply_id"), source.opt("at"))
            "actual_operation" -> pointer(owner, "action", loc.optString("action_id"), loc.opt("version"))
            else -> pointer(owner, loc.optString("kind"), loc.optString("id"), loc.opt("version"))
        }?.also { pointer -> LifeOrigin.attach(pointer, source, loc, chat) }
    }

    /** Immutable input events have one version. A reference never grants the right
     * to edit another record or infer that a retrieved memory happened again. */
    fun resolve(frame: InternalStateFrame, evidence: JSONArray): JSONArray {
        val origins = linkedMapOf<String, JSONObject>()
        for (i in 0 until evidence.length()) {
            val ref = evidence.get(i)
            require(ref is String && ref.isNotBlank()) { "evidence 只接受实际提供的来源编号" }
            val source = frame.materialSources[ref]?.let(::JSONObject)
            val value = when {
                ref in frame.eventIds -> pointer(frame.roleId, "event", ref, 1)
                source?.optString("id") == ref -> origin(source, frame.roleId, frame.chatId)
                else -> null
            }
            requireNotNull(value) { "来源未在本轮实际提供，或缺少可查的原件版本。请先读取原记录。" }
            origins[key(value).toString()] = value
        }
        return JSONArray(origins.values)
    }

    /** Run only on already validated report rows. Preserve normal evidence snapshots
     * and read rights; only the links below are shared across kinds. */
    fun bind(row: JSONObject, frame: InternalStateFrame, events: JSONArray? = null) {
        val kind = row.optString("storage_kind")
        if (kind !in adopted || row.optString("owner") != frame.roleId) return
        val content = row.getJSONObject("content")
        val bindings = content.optJSONObject(if (kind in setOf("experience", "direction")) "bindings" else "source_bindings")
            ?: return
        val links = mutableListOf<JSONObject>()
        bindings.keys().forEach { ref ->
            val binding = bindings.optJSONObject(ref) ?: return@forEach
            val source = binding.optJSONObject("snapshot")
            if (source != null && source.optString("id") == ref) {
                origin(source, frame.roleId, frame.chatId)?.let(links::add)
            } else if (ref in frame.eventIds) {
                pointer(frame.roleId, "event", ref, 1)?.let { pointer ->
                    if (events != null && binding.optString("source") == "user_message")
                        LifeOrigin.attachInput(pointer, binding, events, frame.chatId)
                    links.add(pointer)
                }
                if (binding.optString("source") == "user_message" &&
                    ref == "input:" + frame.id.removePrefix("state-frame:")) row.put("user_input_evidence", ref)
            }
        }
        val refs = content.optJSONArray(if (kind in setOf("experience", "direction")) "related" else "intention_refs")
        if (refs != null) for (i in 0 until refs.length()) {
            val ref = refs.getJSONObject(i)
            pointer(frame.roleId, ref.optString("kind"), ref.optString("id"), ref.opt("version"))?.let(links::add)
        }
        if (links.isNotEmpty()) row.put("origins", JSONArray(links.distinctBy { it.toString() }))
    }

    fun actionLinks(frame: InternalStateFrame, declaration: JSONObject): JSONArray {
        val links = mutableListOf<JSONObject>()
        val refs = declaration.optJSONArray("intention_refs")
        if (refs != null) for (i in 0 until refs.length()) {
            val ref = refs.getJSONObject(i)
            pointer(frame.roleId, ref.getString("kind"), ref.getString("id"), ref.get("version"))?.let(links::add)
        }
        val evidence = declaration.optJSONArray("evidence")
        if (evidence != null) for (i in 0 until evidence.length()) {
            val ref = evidence.getString(i)
            val source = frame.materialSources[ref]?.let(::JSONObject)
            if (source != null && source.optString("id") == ref) {
                origin(source, frame.roleId, frame.chatId)?.let(links::add)
            } else if (ref in frame.eventIds) pointer(frame.roleId, "event", ref, 1)?.let(links::add)
        }
        return JSONArray(links.distinctBy { it.toString() })
    }

    /** Adoption is the observable change. The target version is where the new
     * interpretation lives; neither a claim of remembering nor silence is a change. */
    fun changes(row: JSONObject): List<JSONObject> {
        val kind = row.optString("storage_kind")
        if (kind !in adopted && kind !in setOf("thought", "action", "activity_part")) return emptyList()
        val chat = row.optString("source_chat")
        if (chat.isBlank() || row.optBoolean("withdrawn")) return emptyList()
        val target = record(row) ?: return emptyList()
        val links = row.optJSONArray("origins")
        if (kind != "thought" && links == null) return emptyList()
        val content = row.optJSONObject("content")
        val version = row.getInt("version")
        val change = when (kind) {
            "activity_part" -> if (row.optString("kind") == "waking" && links != null) "waking_note" else return emptyList()
            "action" -> if (row.optString("status") == "completed" && row.optJSONObject("receipt")?.optBoolean("success") == true &&
                links != null) "acted" else return emptyList()
            "thought" -> when {
                row.optString("state") == "drop" -> "released"
                row.optString("state") == "pause" -> "paused"
                version == 1 -> "associated"
                row.optString("state") == "sink" -> "rescheduled"
                else -> "continued"
            }
            else -> when {
                content?.optString("status") in setOf("paused", "deferred") -> "paused"
                content?.optString("status") in setOf("resolved", "ended", "abandoned") -> "released"
                kind == "decision" -> "decided"
                kind == "dream_understanding" || content?.optString("basis") == "reinterpretation" -> "reinterpreted"
                version == 1 -> "associated"
                else -> "continued"
            }
        }
        val time = when (kind) {
            "thought" -> "updated"
            "action" -> "finished_at"
            else -> "at"
        }
        // Imported records without an observed time remain readable. They cannot
        // establish when someone actually chose to revisit a subject.
        val at = (row.opt(time) as? Number)?.toLong() ?: return emptyList()
        val reason = when {
            row.has("user_input_evidence") -> "USER_INPUT_CITED"
            kind == "activity_part" -> "WAKING_CONTEXT"
            kind == "action" -> "COMPLETED_RECEIPT"
            else -> "ADOPTED_" + kind.uppercase()
        }
        val events = mutableListOf<JSONObject>()
        fun add(origin: JSONObject) {
            if (origin.optString("owner") != target.getString("owner")) return
            events += event(chat, kind, change, reason, at, origin, target)
            if (kind == "thought" && row.optBoolean("reinterpreted"))
                events += event(chat, kind, "reinterpreted", reason, at, origin, target)
            if (kind == "dream_understanding") when (content?.optString("recurrence")) {
                "pause" -> events += event(chat, kind, "paused", reason, at, origin, target)
                "release" -> events += event(chat, kind, "released", reason, at, origin, target)
            }
            if (row.has("review_changed")) events += event(chat, kind, "rescheduled", reason, at, origin, target)
        }
        if (links != null) for (i in 0 until links.length()) add(links.getJSONObject(i))
        if (events.isEmpty() && kind == "thought") add(target)
        return events
    }

    private fun key(row: JSONObject) = JSONArray(listOf(row.getString("owner"), row.getString("kind"),
        row.getString("id"), row.getLong("version")))

    fun event(chat: String, receipt: String, kind: String, reason: String, at: Long,
              origin: JSONObject, target: JSONObject? = null): JSONObject {
        // Time of the callback is not part of identity. A repeated transport callback
        // for the same delivery must keep the first receipt, even after a restart.
        val id = JSONArray(listOf(chat, receipt, kind, key(origin), target?.let(::key) ?: JSONObject.NULL)).toString()
        return JSONObject().put("id", id).put("kind", kind).put("at", at)
            .put("reason", reason).put("origin", origin).put("target", target)
    }

    /** Called on first provider output, never on selection, preview or failed attempts.
     * Opening a record and having it selected by the system are separate observations. */
    fun delivered(frame: InternalStateFrame, at: Long): List<JSONObject> {
        val events = linkedMapOf<String, JSONObject>()
        for ((id, raw) in frame.materialSources) {
            val source = JSONObject(raw)
            if (source.optString("id") != id || source.optBoolean("control_state") || source.optBoolean("_write_receipt")) continue
            val origin = origin(source, frame.roleId, frame.chatId) ?: continue
            val opened = source.optString("_opened_by")
            if (source.has("_tool_material") && opened.isBlank()) continue
            if (origin.getString("kind") == "action" && opened.isBlank()) continue
            val kind = if (opened.isNotBlank()) "opened" else "surfaced"
            val reason = when {
                opened.isNotBlank() -> "EXPLICIT_READ"
                source.optBoolean("waking_recall") -> "WAKING_RECALL"
                source.has("surface_reason") -> source.getString("surface_reason")
                source.has("selection_reason") -> source.getString("selection_reason")
                else -> "PROVIDED"
            }
            val event = event(frame.chatId, if (opened.isNotBlank()) opened else frame.id, kind, reason, at, origin)
            events[event.getString("id")] = event
        }
        return events.values.toList()
    }
}
