package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.YearRevisionJournal.Snapshot
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Only the user's visible copy is editable after delivery. Keep the signed-off
 * sender text intact, including the copy kept by an assistant recipient. */
internal object LetterYears {
    const val EDITIONS = "user_calendar_text"
    private val fields = setOf("body", "title")

    private fun readable(role: String, row: JSONObject, now: Long): Boolean {
        if (row.optBoolean("withdrawn")) return false
        val own = row.getString("creator") == SurpriseSide.USER.name
        return when (row.getString("kind")) {
            "draft" -> own && !row.getBoolean("self")
            "letter" -> LetterDisposition(role, row).visible(SurpriseSide.USER, now) &&
                (row.optBoolean("opened_USER") || own && !row.getBoolean("self"))
            else -> false
        }
    }

    fun text(row: JSONObject, side: SurpriseSide, field: String): String {
        val original = row.getString(field)
        if (field !in fields || side != SurpriseSide.USER || row.getString("kind") != "letter") return original
        val edition = row.optJSONObject(EDITIONS)?.optJSONObject(field) ?: return original
        val body = edition.getString("text")
        require(original == body || CalendarYears.addition(original, body)) { "信件副本与原信不符。" }
        return body
    }

    fun snapshot(role: String, row: JSONObject, field: String, now: Long): Snapshot? {
        if (field !in fields || !row.has(field) || !readable(role, row, now)) return null
        val body = text(row, SurpriseSide.USER, field)
        val fields = JSONArray().put(role).put(field)
        for (key in row.keys().asSequence().sorted()) {
            if (key !in setOf("notify_receipts", "body", "title", "draft_editions", EDITIONS))
                fields.put(key).put(row.get(key))
        }
        fields.put(row.getString(field)).put(row.optJSONObject("draft_editions")?.optString(field)).put(row.optJSONObject(EDITIONS)?.optJSONObject(field)?.optString("op"))
        val version = MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        return Snapshot(version, body)
    }

    fun apply(data: JSONObject, role: String, id: String, field: String, now: Long,
              expected: Snapshot, body: String, mutation: String): String? {
        val items = data.optJSONArray("items") ?: return null
        val row = (0 until items.length()).map { items.getJSONObject(it) }.singleOrNull { it.getString("id") == id } ?: return null
        val receipts = data.optJSONObject("letter_year_receipts") ?: JSONObject()
        if (receipts.has(mutation)) return receipts.getString(mutation)
        if (snapshot(role, row, field, now) != expected) return null
        require(body.length <= if (field == "title") 240 else 12000)
        require(CalendarYears.addition(expected.text, body) || CalendarYears.addition(body, expected.text))
        if (row.getString("kind") == "draft") {
            row.put(field, body)
            val versions = row.optJSONObject("draft_editions") ?: JSONObject()
            row.put("draft_editions", versions.put(field, mutation))
        } else {
            val versions = row.optJSONObject(EDITIONS) ?: JSONObject()
            val n = versions.optJSONObject(field)?.getLong("n") ?: 0L
            versions.put(field, JSONObject().put("text", body).put("op", mutation).put("n", Math.addExact(n, 1L)))
            row.put(EDITIONS, versions)
        }
        val version = checkNotNull(snapshot(role, row, field, now)).version
        data.put("letter_year_receipts", receipts.put(mutation, version))
        return version
    }

    /** The immutable envelope must have matched before calling. Equal counters
     * with distinct edits keep a conflict copy in the sync ledger. */
    fun merge(local: JSONObject, remote: JSONObject, result: JSONObject): Boolean {
        if (result.optString("kind") != "letter") return false
        val merged = JSONObject()
        var conflict = false
        for (field in fields) {
            val entries = listOfNotNull(local.optJSONObject(EDITIONS)?.optJSONObject(field),
                remote.optJSONObject(EDITIONS)?.optJSONObject(field))
            if (entries.isEmpty()) continue
            for (entry in entries) {
                val original = result.getString(field)
                val body = entry.getString("text")
                require(entry.getLong("n") > 0 && entry.getString("op").isNotBlank() &&
                    (original == body || CalendarYears.addition(original, body)))
            }
            if (entries.size == 2 && entries[0].getLong("n") == entries[1].getLong("n") &&
                entries[0].getString("text") != entries[1].getString("text")) conflict = true
            merged.put(field, entries.maxWith(compareBy<JSONObject> { it.getLong("n") }.thenBy { it.getString("op") }))
        }
        if (merged.length() > 0) result.put(EDITIONS, merged)
        return conflict
    }
}
