package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import java.security.MessageDigest
import java.time.LocalDate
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
    val fields = mapOf("diary" to setOf("title", "text"),
        "source" to setOf("title", "progress"), "entry" to setOf("title", "summary", "note", "user_note"))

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
        "entry" -> if (row.has("entry_instance")) JSONArray().put(row.getLong("added")).put(row.getString("entry_instance"))
            else row.getLong("added")
        else -> 0L // sources have a generated UUID
    })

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

    fun marker(part: String, row: JSONObject, role: String, ai: Boolean, expected: String): JSONObject {
        validateId(part, row.getString("id"))
        check(allows(part, row, role, ai)) { "只能删除获准处理的记录或本人批注。" }
        check(expected == proof(part, row)) { "记录已变更，请刷新后再确认。" }
        return JSONObject().put("kind", part).put("id", row.getString("id"))
            .put("origin", origin(part, row)).put("revision", revision(part, row))
            .put("proof", expected).put("by", if (ai) "assistant" else "user")
    }

    /** One exact certificate per observed head, using the existing wire format.
     * A peer can still recognize a shared ancestor without treating every lower
     * version or earlier wall-clock time as a predecessor. */
    fun markers(part: String, row: JSONObject, role: String, ai: Boolean, expected: String): List<JSONObject> {
        val current = marker(part, row, role, ai, expected)
        val seen = row.optJSONObject(PARENTS)?.optJSONArray(part) ?: return listOf(current)
        return buildList {
            add(current)
            for (index in 0 until seen.length()) {
                val prior = seen.getJSONArray(index)
                add(JSONObject(current.toString()).put("revision", prior.getLong(0)).put("proof", prior.getString(1)))
            }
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

    fun normalize(text: String, previous: String? = null, authoredOn: LocalDate? = null): String =
        if (text == previous) text else CalendarYears.forSave(text, CalendarYears.Context(CalendarYears.Source.PROSE, authoredOn))

    /** Per-field versions allow a title and its text to be reviewed as independent
     * changes while detecting an intervening edit even if the old words were put back. */
    fun edited(row: JSONObject, vararg names: String) {
        val versions = row.optJSONObject(EDITS) ?: JSONObject()
        for (name in names) versions.put(name, UUID.randomUUID().toString())
        row.put(EDITS, versions)
    }

    fun snapshot(row: JSONObject, kind: String, field: String, binding: String): Snapshot {
        require(field in fields.getValue(kind))
        val text = row.getString(field)
        val version = hash(binding, origin(kind, row), field, text, row.optJSONObject(EDITS)?.optString(field).orEmpty(),
            if (kind == "diary") row.optString("date") else "")
        return Snapshot(version, text)
    }

    fun yearLimit(kind: String, field: String) = when (field) {
        "title" -> if (kind == "entry") 200 else 160
        "progress" -> 2000
        "note", "user_note" -> 6000
        else -> 12000
    }

    /** Call on the detached current row under the store's write lock. The caller
     * must commit the receipt and replacement in the very same document/SQL row. */
    fun revise(row: JSONObject, kind: String, field: String, binding: String, expected: Snapshot,
               replacement: String, mutationId: String, commit: (JSONObject) -> Unit): String? {
        require(field in fields.getValue(kind) && mutationId.isNotBlank())
        val receipts = row.optJSONObject(RECEIPTS) ?: JSONObject()
        val request = hash(binding, kind, field, expected.version, expected.text, replacement)
        receipts.optJSONObject(mutationId)?.let {
            require(it.getString("request") == request) { "修订编号已用于其他内容。" }
            return it.getString("version")
        }
        if (!row.has(field) || snapshot(row, kind, field, binding) != expected) return null
        require(replacement.length in 1..yearLimit(kind, field)) { "补年后内容超出长度限制，请先手动编辑。" }
        // Diary changes share writeDiary with ordinary edits.
        if (kind != "diary") advance(row, kind)
        if (field == "note" || field == "user_note") advance(row, field)
        row.put(field, replacement)
        edited(row, field)
        val version = snapshot(row, kind, field, binding).version
        receipts.put(mutationId, JSONObject().put("version", version).put("request", request))
        row.put(RECEIPTS, receipts)
        commit(row)
        return version
    }

    fun publicRow(row: JSONObject): JSONObject = archiveCopy(row).apply {
        remove(RECEIPTS)
        remove(EDITS)
    }
}
