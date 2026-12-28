package com.ai.assistance.operit.data.sync

import com.ai.assistance.operit.core.companion.LetterDisposition
import com.ai.assistance.operit.core.companion.LetterYears
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Resolve two non-null mail:<id> replicas before the host installs any attachments. */
internal object LetterReplicaMerge {
    data class Result(val value: JSONObject, val preserve: Boolean)

    fun merge(id: String, base: JSONObject?, local: JSONObject, remote: JSONObject): Result {
        require(id.isNotBlank() && local.getString("id") == id && remote.getString("id") == id)
        LetterDisposition.validate(local)
        LetterDisposition.validate(remote)
        // Public IDs came from the draft on +442. A confirmed independent send is
        // not a revision of the withdrawn letter. Carry the entire sealed branch
        // only until the host installs it under a deterministic separate key.
        if (LetterDisposition.distinctDeliveries(local, remote) &&
            (base?.optString("kind") == "draft" || listOf(local, remote).any {
                LetterDisposition.isDeleted(it) || it.has("draft_source") || it.has("delivery_id")
            })) {
            val ordered = listOf(local, remote).sortedWith(compareByDescending<JSONObject> {
                LetterDisposition.isDeleted(it)
            }.thenBy { forkId(id, it) }.thenBy { it.optString("delivery_id") })
            return Result(JSONObject(ordered[0].toString()).put("_recover", JSONObject(ordered[1].toString())), true)
        }
        if (local.optBoolean("withdrawn") || remote.optBoolean("withdrawn")) {
            LetterDisposition.merge(local, remote)?.let { resolved ->
                val draft = listOf(local, remote).singleOrNull { it.optString("kind") == "draft" }
                if (LetterDisposition.isDeleted(resolved) && draft != null) {
                    require(draft.getString("creator") == resolved.getString("creator"))
                    val ancestor = base?.takeIf { it.optString("kind") == "draft" &&
                        it.optString("id") == id && it.optString("creator") == draft.getString("creator") }
                    val sent = resolved.optString("draft_source").ifBlank {
                        ancestor?.let(LetterDisposition::draftFingerprint).orEmpty()
                    }
                    val changed = sent.isNotEmpty() && sent != LetterDisposition.draftFingerprint(draft)
                    if (changed) return Result(resolved.put("_recover", JSONObject(draft.toString())), true)
                }
                // An early tombstone may have no sent-envelope proof. When the
                // shared ancestor is still a draft we cannot assert that this body
                // was the deleted send. Preserve it privately, never as a delivery.
                if (LetterDisposition.isDeleted(resolved) && !resolved.has("envelope_hash") &&
                    !resolved.has("delivery_id") && base?.optString("kind") == "draft" &&
                    base.optString("id") == id && base.optString("creator") == resolved.getString("creator")) {
                    val candidate = listOf(local, remote).singleOrNull { it.optString("kind") == "letter" &&
                        it.has("body") && !it.optBoolean("self") && !it.optBoolean("withdrawn") }
                    if (candidate != null) {
                        val copy = JSONObject().put("kind", "draft").put("self", false).put("secret", false)
                            .put("title", candidate.optString("title")).put("parts", JSONArray())
                        for (name in listOf("id", "creator", "created_at", "body", "media",
                            "stationery", "signature", "reply_to")) if (candidate.has(name)) copy.put(name, candidate.get(name))
                        return Result(resolved.put("_recover", copy), true)
                    }
                }
                return Result(resolved, false)
            }
            val live = if (local.optBoolean("withdrawn")) remote else local
            val gone = if (local.optBoolean("withdrawn")) local else remote
            // The +442 cancel action loses to a concurrent opening or contribution.
            val committed = live.optBoolean("opened_USER") || live.optBoolean("opened_ASSISTANT") ||
                live.parts().any { it.getString("by") != live.getString("creator") }
            return Result(if (committed) live else gone, false)
        }

        // Even a matching ID, author and time do not prove that two bodies are the
        // same. Choose an intact version BEFORE merging any recipient state.
        if (!samePayload(local, remote)) {
            if (local.toString() == base?.toString() && local.getString("kind") == "draft")
                return Result(remote, false)
            if (remote.toString() == base?.toString() && remote.getString("kind") == "draft")
                return Result(local, false)
            val (winner, other) = if (remote.getString("kind") == "draft" && local.getString("kind") != "draft")
                local to remote else remote to local
            val result = JSONObject(winner.toString())
            if (other.getString("kind") == "draft") result.put("_recover", JSONObject(other.toString()))
            return Result(result, true)
        }

        val merged = LetterDisposition.merge(local, remote) ?: JSONObject(remote.toString())
        for (field in listOf("delivery_id", "draft_source")) {
            if (!merged.has(field) && local.has(field)) merged.put(field, local.getString(field))
        }
        for (field in listOf("opened_USER", "opened_ASSISTANT")) if (local.optBoolean(field)) merged.put(field, true)
        val receipts = sortedSetOf<String>()
        for (letter in listOf(local, remote)) letter.optJSONArray("notify_receipts")?.let { ids ->
            for (i in 0 until ids.length()) receipts.add(ids.getString(i))
        }
        if (receipts.isNotEmpty()) merged.put("notify_receipts", JSONArray(receipts.toList()))
        if (local.has("fired_at")) merged.put("fired_at", minOf(local.getLong("fired_at"), remote.optLong("fired_at", Long.MAX_VALUE)))
        // Legacy parts have no ID. Their immutable prefix position and contents
        // distinguish them without coalescing identical new contributions.
        val parts = linkedMapOf<String, JSONObject>()
        for (letter in listOf(remote, local)) letter.parts().forEachIndexed { i, part ->
            val partId = if (part.has("part_id")) part.getString("part_id") else {
                val hash = MessageDigest.getInstance("SHA-256").digest(part.toString().toByteArray())
                "$i-" + hash.joinToString("") { "%02x".format(it) }
            }
            parts[partId] = part
        }
        merged.put("parts", JSONArray(parts.values.toList()))
        return Result(merged, LetterYears.merge(local, remote, merged))
    }

    fun forkId(id: String, row: JSONObject): String {
        val identity = LetterDisposition.envelope(row) ?: JSONArray().put(row.getString("creator"))
            .put(row.getBoolean("self")).put(row.getLong("created_at")).put(row.optString("draft_source")).toString()
        return java.util.UUID.nameUUIDFromBytes(("delivery:$id:" + identity).toByteArray()).toString()
            .also { require(it != id) }
    }

    /** Replaying a split delivery never replaces local opens, a newer disposition,
     * a cancelled copy or its notification history. No merge-only fields reach disk. */
    fun installFork(letters: MutableMap<String, JSONObject>, id: String, incoming: JSONObject) {
        val copy = forkId(id, incoming)
        val row = JSONObject(incoming.toString()).put("id", copy)
        val prior = letters[copy]
        val resolved = if (prior == null) row else {
            require(!prior.has("kind") || (prior.getString("creator") == row.getString("creator") &&
                prior.getString("kind") == row.getString("kind") && !LetterDisposition.distinctDeliveries(prior, row))) { "投递副本编号冲突。" }
            merge(copy, null, prior, row).value
        }
        require(!resolved.has("_recover"))
        LetterDisposition.validate(resolved)
        letters[copy] = resolved
    }

    private val mutableFields = setOf("opened_USER", "opened_ASSISTANT", "fired_at", "parts",
        "notify_receipts", "mail_epoch", "mail_discarded", LetterDisposition.COLLECTIONS, LetterYears.EDITIONS)

    private fun samePayload(a: JSONObject, b: JSONObject): Boolean {
        // Only joint envelopes may add parts independently. Never blend payload
        // from a conflicting imported letter with a receipt for the original.
        if (a.optString("kind") == "letter" && a.optJSONArray("parts")?.toString() !=
            b.optJSONArray("parts")?.toString()) return false
        val keys = a.keys().asSequence().toSet() + b.keys().asSequence().toSet()
        return keys.all { key ->
            if (key in mutableFields || (key in setOf("delivery_id", "draft_source") &&
                    (!a.has(key) || !b.has(key)))) return@all true
            val left = a.opt(key)
            val right = b.opt(key)
            // org.json may narrow a millisecond value to Int when reloading it.
            if (left is Number && right is Number) left.toString() == right.toString()
            else a.has(key) && b.has(key) && left == right
        }
    }

    private fun JSONObject.parts(): List<JSONObject> {
        val array = optJSONArray("parts") ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }
}
