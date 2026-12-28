package com.ai.assistance.operit.data.sync

import org.json.JSONArray
import org.json.JSONObject

/** Keep immutable revisions and per-field corrections when a peer restores a prior manifest.
 * Only the subsequent deletion projection may remove a note, chapter or historic version. */
internal object StudyContinuity {
    private fun rows(book: JSONObject, field: String): Map<String, JSONObject> {
        val array = book.getJSONArray(field)
        return (0 until array.length()).map { array.getJSONObject(it) }
            .associateBy { it.getString("id") }.also { require(it.size == array.length()) }
    }

    private fun history(row: JSONObject): List<String> {
        val array = row.getJSONArray("history")
        return (0 until array.length()).map { array.getString(it) }
    }

    fun preserve(decision: CompanionMerge.Result, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result {
        if (local == null || remote == null) return decision
        require(local.getString("id") == remote.getString("id"))
        val out = JSONObject(requireNotNull(decision.value).toString())
        val left = local.optJSONObject("year_receipts") ?: JSONObject()
        val right = remote.optJSONObject("year_receipts") ?: JSONObject()
        val receipts = JSONObject()
        for (key in (left.keys().asSequence() + right.keys().asSequence()).toSortedSet()) {
            require(!left.has(key) || !right.has(key) || left.getString(key) == right.getString(key))
            receipts.put(key, if (left.has(key)) left.getString(key) else right.getString(key))
        }
        if (receipts.length() > 0) out.put("year_receipts", receipts)
        val knownLeft = left.keys().asSequence().map { left.getString(it) }.toSet()
        val knownRight = right.keys().asSequence().map { right.getString(it) }.toSet()
        var conflict = decision.preserve

        // An explicit undo has a new token and includes its predecessor in the receipts.
        fun corrected(a: JSONObject, b: JSONObject, selected: JSONObject, field: String) {
            val marker = "year_$field"
            val x = a.optString(marker)
            val y = b.optString(marker)
            val owner = when {
                x == y -> return
                x.isEmpty() -> b
                y.isEmpty() -> a
                y in knownLeft && x !in knownRight -> a
                x in knownRight && y !in knownLeft -> b
                else -> {
                    conflict = true
                    if (x > y) a else b
                }
            }
            selected.put(marker, owner.getString(marker)).put(field, owner.getString(field))
        }

        corrected(local, remote, out, "title")
        for (field in listOf("chapters", "notes")) {
            val a = rows(local, field)
            val b = rows(remote, field)
            val chosen = rows(out, field)
            val merged = JSONArray()
            for (id in chosen.keys + a.keys + b.keys) {
                val x = a[id]
                val y = b[id]
                if (x == null || y == null) {
                    merged.put(requireNotNull(x ?: y))
                    continue
                }
                if (field == "notes") {
                    require(x.getString("author") == y.getString("author") &&
                        x.getString("operation") == y.getString("operation"))
                    val note = JSONObject((chosen[id] ?: y).toString())
                    corrected(x, y, note, "text")
                    merged.put(note)
                    continue
                }
                val xv = x.getString("version")
                val yv = y.getString("version")
                val xh = history(x)
                val yh = history(y)
                val tip = when {
                    xv == yv -> chosen[id] ?: y
                    yv in xh && xv !in yh -> x
                    xv in yh && yv !in xh -> y
                    else -> {
                        conflict = true
                        if (xv > yv) x else y
                    }
                }
                val current = tip.getString("version")
                val versions = (history(tip) + (xh + yh + xv + yv).toSortedSet()).distinct() - current
                merged.put(JSONObject(tip.toString()).put("history", JSONArray(versions)))
            }
            out.put(field, merged)
        }
        return CompanionMerge.Result(out, conflict)
    }
}
