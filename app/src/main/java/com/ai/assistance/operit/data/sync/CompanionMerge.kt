package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.companion.PrivateTimePolicy
import org.json.JSONArray
import org.json.JSONObject

/** The common ancestor is a local snapshot of the last acknowledged revision, never a phone clock. */
internal object CompanionMerge {
    data class Result(val value: JSONObject?, val preserve: Boolean)

    fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): Result {
        if (same(local, remote) || same(local, base)) return Result(remote, false)
        if (same(remote, base) && base != null) return Result(local, false)
        if (local == null || remote == null) return Result(remote, true)
        val book = key.startsWith("book:")
        val plan = key.startsWith("private_time_plan:")
        val repeat = key.startsWith("calendar_repeats:")
        if (!book && !plan && !repeat) return Result(remote, true)

        val byId = when {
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
                field in setOf("version", "updated_at", "updated") ->
                    out.put(field, maxOf(local.optLong(field), remote.optLong(field)))
                else -> out.put(field, select(base?.opt(field), local.opt(field), remote.opt(field)))
            }
        }
        if (!book && !same(out, remote)) out.put("version", out.getLong("version") + 1)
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
