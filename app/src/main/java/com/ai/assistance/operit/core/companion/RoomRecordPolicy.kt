package com.ai.assistance.operit.core.companion

import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Reading annotations have separate authors. Entry IDs are URL hashes, so the
 * original add time is also part of the identity of a saved article. */
internal object RoomRecordPolicy {
    private val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val digestPattern = Regex("[0-9a-f]{64}")
    private val markerFields = setOf("kind", "id", "origin", "revision", "proof", "by")
    private const val RECEIPTS = "_room_year_receipts"
    private const val EDITS = "_room_edits"
    private const val PARENTS = "_room_parents"

    fun kind(part: String): String = when (part) {
        "diary", "entry", "source" -> part
        "note", "user_note" -> "entry"
        else -> error("请选择日记、资料、来源或本人批注。")
    }

    fun validateId(type: String, id: String) {
        require(if (kind(type) == "entry") digestPattern.matches(id) else idPattern.matches(id)) { "记录编号无效。" }
    }

    private fun hash(vararg values: Any): String {
        val text = JSONArray(values.toList()).toString()
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }
    }

    private fun origin(part: String, row: JSONObject) = hash(kind(part), row.getString("id"), when (kind(part)) {
        "diary" -> row.getLong("created")
        "entry" -> {
            // Pre-index imports may have no add time. Keep unknown distinct from a real epoch.
            val added = if (row.isNull("added")) JSONObject.NULL else row.getLong("added")
            if (row.has("entry_instance")) JSONArray().put(added).put(row.getString("entry_instance")) else added
        }
        else -> 0L // sources have a generated UUID
    })

    // Editor concurrency is local to the user's field. The shared noted_at also
    // advances on an assistant reflection and remains part of legacy removal proofs.
    fun userNotePreview(row: JSONObject) = hash(
        origin("user_note", row), row.optString("user_note"), row.opt("user_note_at") ?: JSONObject.NULL,
        row.optString("user_note_edit_id"), row.opt("_removed_user_note") ?: JSONObject.NULL
    )

    private fun revision(part: String, row: JSONObject): Long = when (part) {
        "diary" -> row.getLong("version")
        "note" -> row.optLong("ai_note_at", row.optLong("noted_at"))
        "user_note" -> row.optLong("user_note_at", row.optLong("noted_at"))
        "source" -> maxOf(row.optLong("updated"), row.optLong("progress_at"))
        else -> listOf("added", "fetched", "noted_at", "updated", "ai_note_at", "user_note_at").maxOf { row.optLong(it) }
    }

    fun proof(part: String, row: JSONObject): String {
        val keys = when (part) {
            "diary" -> listOf("date", "title", "text")
            "entry" -> listOf("title", "summary", "url", "body", "note", "user_note")
            "source" -> listOf("title", "kind", "address", "progress", "hours", "enabled")
            else -> listOf(part)
        }
        val content = JSONArray(keys.map { row.optString(it) })
        // A new edit has its own identity even when two offline devices produce
        // identical text at the same instant. Legacy rows have no edit ID.
        if (row.has("${part}_edit_id")) content.put(row.getString("${part}_edit_id"))
        return hash(part, origin(part, row), revision(part, row), content)
    }

    /** Record a direct observation before changing the head. Independent note
     * slots do not inherit each other's edits. Only the current head needs its
     * compact list of predecessor proofs, never the public or archived copies. */
    fun advance(row: JSONObject, part: String, previous: JSONObject? = row) {
        val parents = row.optJSONObject(PARENTS) ?: JSONObject()
        if (previous != null && (part != "note" && part != "user_note" || previous.optString(part).isNotBlank())) {
            require(origin(part, row) == origin(part, previous))
            val seen = previous.optJSONObject(PARENTS)?.optJSONArray(part) ?: JSONArray()
            val ancestors = if (row === previous) seen else JSONArray(seen.toString())
            ancestors.put(JSONArray().put(revision(part, previous)).put(proof(part, previous)))
            parents.put(part, ancestors)
        } else parents.remove(part)
        row.put(PARENTS, parents).put("${part}_edit_id", UUID.randomUUID().toString())
    }

    fun recordNoteRemoval(row: JSONObject, part: String, marker: JSONObject) {
        require(part == "note" || part == "user_note")
        // Applying the same operation to the same article on both devices
        // should produce the same next article, unlike two independent edits.
        val nextId = hash(proof("entry", row), key(marker))
        advance(row, "entry")
        row.put("entry_edit_id", nextId).remove("${part}_edit_id")
        row.getJSONObject(PARENTS).remove(part)
    }

    fun archiveCopy(row: JSONObject): JSONObject = JSONObject(row.toString()).apply { remove(PARENTS) }

    fun allows(part: String, row: JSONObject, role: String, ai: Boolean): Boolean {
        if (row.optString("owner", role) != role || row.optBoolean("_room_deleted")) return false
        return when (part) {
            "diary" -> row.getString("author") in setOf(role, "user") && (!ai ||
                (row.getString("author") == role && row.optString("edited_by", role) == role))
            "source" -> !ai || row.optString("created_by") == role && row.optString("updated_by") != "user"
            "entry" -> !ai || row.optString("added_by") == role && row.optString("user_note").isBlank()
            "note" -> ai && row.optString("note").isNotBlank()
            "user_note" -> !ai && row.optString("user_note").isNotBlank()
            else -> false
        }
    }

    /** No raw note, title, author ID, address or attachment may travel in a marker. */
    fun key(marker: JSONObject): String {
        require(marker.keys().asSequence().toSet() == markerFields)
        val part = marker.getString("kind")
        val id = marker.getString("id")
        validateId(part, id)
        require(marker.get("revision") is Int || marker.get("revision") is Long)
        require(marker.getLong("revision") >= 0 && marker.getString("by") in setOf("user", "assistant"))
        require(digestPattern.matches(marker.getString("origin")) && digestPattern.matches(marker.getString("proof")))
        return hash(part, id, marker.getString("origin"), marker.getLong("revision"), marker.getString("proof"), marker.getString("by"))
    }

    fun applies(marker: JSONObject, row: JSONObject, role: String): Boolean {
        key(marker)
        val part = marker.getString("kind")
        if (row.optString("id") != marker.getString("id") ||
            !allows(part, row, role, marker.getString("by") == "assistant") ||
            origin(part, row) != marker.getString("origin")) return false
        val seen = marker.getLong("revision")
        val local = revision(part, row)
        return local == seen && proof(part, row) == marker.getString("proof")
    }

    /** Per-field versions allow a title and its text to be reviewed as independent
     * changes while detecting an intervening edit even if the old words were put back. */
    fun edited(row: JSONObject, vararg names: String) {
        val versions = row.optJSONObject(EDITS) ?: JSONObject()
        for (name in names) versions.put(name, UUID.randomUUID().toString())
        row.put(EDITS, versions)
    }

    fun publicRow(row: JSONObject): JSONObject = archiveCopy(row).apply {
        remove(RECEIPTS)
        remove(EDITS)
    }
}
