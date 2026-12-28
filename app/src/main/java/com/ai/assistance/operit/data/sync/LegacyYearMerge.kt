package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.chronology.CalendarYears
import com.ai.assistance.operit.core.chronology.MemoryYearText
import org.json.JSONException
import org.json.JSONObject

/** Only an identified, dated transition in this UUID's own history overrides
 * the ordinary replica policy. A later undo is itself a new history entry. */
internal object LegacyYearMerge {
    fun decide(key: String, local: JSONObject?, remote: JSONObject?, headHash: String,
               headRevision: Long = 0): CompanionMerge.Result? {
        if (remote == null || local?.toString() == remote.toString()) return null
        val incoming = note(key, remote) ?: return null
        if (local == null) {
            // The local phone removed a previously observed note. Never let
            // an offline date correction recreate it. A first download is different.
            return if ((headHash != "-" || headRevision > 0) && incoming.lastIsYear()) CompanionMerge.Result(null, false) else null
        }
        val here = note(key, local) ?: return null
        if (local.getLong("created") != remote.getLong("created")) return null
        return when {
            here.succeeds(incoming) -> CompanionMerge.Result(local, false)
            incoming.succeeds(here) -> CompanionMerge.Result(remote, false)
            // A concurrent, genuine local edit takes precedence over a peer's
            // date-only change. Leave other conflicts to the existing policy.
            incoming.lastIsYear() && !here.lastIsYear() && signature(local.toString()) != headHash &&
                here.sameOrigin(incoming) && here.body() != incoming.body() -> CompanionMerge.Result(local, false)
            else -> null
        }
    }

    private class Note(val row: JSONObject, val prior: List<JSONObject>) {
        fun body(i: Int = prior.size): String {
            val value = prior.getOrNull(i) ?: row
            return value.getString("title") + "\n" + value.getString("content")
        }

        fun sameOrigin(other: Note): Boolean {
            val start = prior.firstOrNull() ?: row
            val theirs = other.prior.firstOrNull() ?: other.row
            return start.getString("title") == theirs.getString("title") && start.getString("content") == theirs.getString("content")
        }

        fun lastIsYear() = prior.isNotEmpty() && isYear(prior.lastIndex)

        private fun isYear(i: Int): Boolean {
            val step = prior[i]
            if (step.optString("reason") != MemoryYearText.REASON || step.optString("replaced_by_kind") != "repair") return false
            val before = body(i)
            val after = body(i + 1)
            return CalendarYears.addition(before, after) || CalendarYears.addition(after, before)
        }

        fun succeeds(other: Note): Boolean {
            val index = other.prior.size
            if (prior.size <= index || prior[index].getString("title") != other.row.getString("title") ||
                prior[index].getString("content") != other.row.getString("content")) return false
            if (other.prior.indices.any { prior[it].toString() != other.prior[it].toString() }) return false
            return prior.indices.any(::isYear)
        }
    }

    private fun note(key: String, row: JSONObject): Note? {
        if (key.isBlank() || row.optString("uuid") != key || row.opt("created") !is Number ||
            row.opt("title") !is String || row.opt("content") !is String) return null
        val prefix = "continuity:revision:$key:"
        val list = row.optJSONArray("properties") ?: return null
        val history = mutableMapOf<Int, JSONObject>()
        for (i in 0 until list.length()) {
            val property = list.optJSONObject(i) ?: return null
            val name = property.optString("key")
            if (name.startsWith("daily:")) return null
            if (!name.startsWith(prefix)) continue
            val n = name.removePrefix(prefix).toIntOrNull() ?: return null
            val value = try { JSONObject(property.getString("value")) } catch (_: JSONException) { return null }
            if (n < 1 || name != prefix + n || value.optString("uuid") != key || value.optInt("version") != n ||
                value.opt("created_at") !is Number || value.getLong("created_at") != row.getLong("created") ||
                value.opt("title") !is String || value.opt("content") !is String || history.put(n, value) != null) return null
        }
        return Note(row, List(history.size) { history[it + 1] ?: return null })
    }
}
