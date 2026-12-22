package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.companion.PrivateTimePolicy
import org.json.JSONArray
import org.json.JSONObject

/** The common ancestor is a local snapshot of the last acknowledged revision, never a phone clock. */
internal object CompanionMerge {
    data class Result(val value: JSONObject?, val preserve: Boolean)

    fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?, runner: Boolean? = null): Result {
        if (same(local, remote) || same(local, base)) return Result(remote, false)
        if (same(remote, base) && base != null) return Result(local, false)
        if (local == null || remote == null) return Result(remote, true)
        val book = key.startsWith("book:")
        val plan = key.startsWith("private_time_plan:")
        val repeat = key.startsWith("calendar_repeats:")
        val wallet = key == "wallet"
        if (!book && !plan && !repeat && !wallet) return Result(remote, true)

        val byId = when {
            wallet -> setOf("accounts", "debts", "wishes", "entries")
            book -> setOf("chapters", "notes", "events")
            plan -> setOf("items")
            else -> setOf("rules")
        }
        var conflict = base == null
        fun select(old: Any?, here: Any?, there: Any?): Any? {
            if (same(here, there) || same(here, old)) return there
            if (same(there, old)) return here
            conflict = true
            return there
        }
        fun index(array: JSONArray?): Map<String, JSONObject> {
            if (array == null) return emptyMap()
            return (0 until array.length()).map { array.getJSONObject(it) }
                .associateBy { it.getString("id") }.also { require(it.size == array.length()) }
        }
        val out = JSONObject()
        val fields = remote.keys().asSequence().toMutableSet().apply { addAll(local.keys().asSequence()) }
        for (field in fields) {
            when {
                field in byId -> {
                    val before = index(base?.optJSONArray(field))
                    val left = index(local.optJSONArray(field))
                    val right = index(remote.optJSONArray(field))
                    val rows = (right.keys + left.keys).mapNotNull { id ->
                        val selected = select(before[id], left[id], right[id]) as JSONObject?
                        val other = left[id]
                        if (plan && runner != null && other != null && right[id] != null &&
                            !same(other, right[id]) && !same(before[id], other) && !same(before[id], right[id])) {
                            // A reminder arriving while the runner is saving progress must not
                            // resurrect a finished item or erase the active checkpoint.
                            val owner = if (runner) other else right.getValue(id)
                            val peer = if (runner) right.getValue(id) else other
                            // Adding a comment changes the whole slot on disk. A comment
                            // on an older checkpoint must not roll the runner back to it.
                            val previous = before[id]
                            if (previous != null && peer.optInt("user_comment_count") > previous.optInt("user_comment_count")) {
                                val slotFields = previous.keys().asSequence().toSet() + peer.keys().asSequence().toSet()
                                if (slotFields.all { it == "annotation_thread" || it == "user_comment_count" ||
                                        same(previous.opt(it), peer.opt(it)) }) {
                                    return@mapNotNull JSONObject(owner.toString())
                                        .put("annotation_thread", peer.getString("annotation_thread"))
                                        .put("user_comment_count", maxOf(owner.optInt("user_comment_count"), peer.getInt("user_comment_count")))
                                }
                            }
                            val request = peer.optString("manual_resume_requested")
                            if (owner.optString("status") in PrivateTimePolicy.terminal) return@mapNotNull owner
                            if (request.isNotBlank() && request != before[id]?.optString("manual_resume_requested") &&
                                peer.optString("manual_resume_by") in setOf("user","assistant"))
                                return@mapNotNull JSONObject(owner.toString()).put("manual_resume_requested", request)
                                    .put("manual_resume_by", peer.getString("manual_resume_by"))
                            if (owner.optBoolean("started") && peer.optString("status") == "planned") return@mapNotNull owner
                        }
                        if (field == "chapters" && selected != null && other != null &&
                            selected.getString("version") != other.getString("version")) {
                            // An offline edit of the same chapter remains readable as a past revision.
                            val history = linkedSetOf<String>()
                            for (row in listOf(other,selected)) {
                                val versions = row.getJSONArray("history")
                                for (i in 0 until versions.length()) history.add(versions.getString(i))
                                history.add(row.getString("version"))
                            }
                            history.remove(selected.getString("version"))
                            JSONObject(selected.toString()).put("history",JSONArray(history.toList()))
                        } else selected
                    }
                    if (plan) {
                        try { PrivateTimePolicy.validateCapacity(rows) }
                        catch (_: IllegalArgumentException) { return Result(remote, true) }
                    }
                    out.put(field, JSONArray(if (plan) rows.sortedBy { it.getLong("start") } else rows))
                }
                book && field == "user_viewed_versions" -> {
                    fun versions(row: JSONObject): List<String> {
                        val a = row.optJSONArray(field) ?: return emptyList()
                        return (0 until a.length()).map { a.getString(it) }
                    }
                    out.put(field, JSONArray((versions(remote) + versions(local)).distinct()))
                }
                (wallet && field == "revision") || field in setOf("version", "updated_at", "updated") ->
                    out.put(field, maxOf(local.optLong(field), remote.optLong(field)))
                else -> out.put(field, select(base?.opt(field), local.opt(field), remote.opt(field)))
            }
        }
        if (!book && !same(out, remote)) {
            val field = if (wallet) "revision" else "version"
            out.put(field, Math.addExact(out.getLong(field), 1L))
        }
        return Result(out, conflict)
    }

    private fun same(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a is JSONObject && b is JSONObject -> a.length() == b.length() &&
            a.keys().asSequence().all { b.has(it) && same(a.get(it), b.get(it)) }
        a is JSONArray && b is JSONArray -> a.length() == b.length() &&
            (0 until a.length()).all { same(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal()) == 0
        else -> a != null && a == b
    }
}
