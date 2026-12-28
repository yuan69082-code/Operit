package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * A single host-selected letter inside the locked surprises:<role> document.
 * Each collection belongs to the addressee and survives any release or deletion
 * that did not observe it. The old epoch is retained for pre-event records.
 * Discard is independent and permanent for the addressee only.
 */
internal class LetterDisposition(private val role: String, private val row: JSONObject) {
    init {
        require(role.isNotBlank() && !role.startsWith("group:") && !role.startsWith("unassigned:"))
        require(row.getString("kind") == "letter" && row.getString("id").isNotBlank())
        validate(row)
    }

    private val sender = SurpriseSide.valueOf(row.getString("creator"))
    private val self = row.getBoolean("self")
    private fun incoming(side: SurpriseSide) = !self && side != sender

    fun visible(side: SurpriseSide, now: Long): Boolean {
        if (row.optBoolean("withdrawn")) return false
        if (side == sender) return true
        return !self && !isDiscarded(row) &&
            (!row.optBoolean("secret") || now >= row.optLong("at") || row.optBoolean("opened_$side"))
    }

    // Bind confirmation to the role, viewer, payload and disposition. Notification
    // acknowledgements are transport bookkeeping, never a new edition of the letter.
    private fun version(side: SurpriseSide): String {
        val fields = JSONArray().put(role).put(side.name)
        for (key in row.keys().asSequence().filter { it != "notify_receipts" }.sorted()) {
            fields.put(key).put(row.get(key))
        }
        return MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private fun allowed(side: SurpriseSide, action: String): Boolean = when (action) {
        "collect" -> incoming(side) && row.optBoolean("opened_$side") && !isCollected(row)
        "uncollect" -> incoming(side) && isCollected(row)
        "discard" -> incoming(side)
        "delete" -> side == sender && !isCollected(row)
        else -> false
    }

    fun project(side: SurpriseSide, now: Long, result: JSONObject): JSONObject {
        check(visible(side, now)) { "找不到这封信。" }
        return result.put("expected_version", version(side))
            .put("collected", isCollected(row))
            .put("can_collect", allowed(side, "collect"))
            .put("can_uncollect", allowed(side, "uncollect"))
            .put("can_discard", allowed(side, "discard"))
            .put("can_delete", allowed(side, "delete"))
            .put("can_cancel", result.optBoolean("can_cancel") && side == sender && !isCollected(row))
    }

    /** Caller holds the same role lock from lookup through commit and attachment cleanup. */
    fun apply(side: SurpriseSide, now: Long, action: String, id: String, expectedVersion: String): JSONObject {
        check(row.getString("id") == id && visible(side, now)) { "找不到这封信。" }
        check(expectedVersion == version(side)) { "这封信的状态已变化，请重新查看后再操作。" }
        check(action != "delete" || !isCollected(row)) { "收信人已经典藏，寄件人不能删除。" }
        check(allowed(side, action)) { "你现在不能对这封信执行此操作。" }
        when (action) {
            "collect" -> history(row).collect().write(row)
            "uncollect" -> history(row).release().write(row)
            "discard" -> {
                history(row).release().write(row)
                row.put(DISCARDED, true)
            }
            "delete" -> {
                val tombstone = deleted(row)
                row.keys().asSequence().toList().forEach { row.remove(it) }
                tombstone.keys().forEach { row.put(it, tombstone.get(it)) }
            }
        }
        return JSONObject().put("id", id).put("action", action).put("saved", true)
            .put("collected", isCollected(row)).put("discarded", action == "discard")
            .put("deleted", isDeleted(row))
    }

    companion object {
        private const val EPOCH = "mail_epoch"
        private const val DISCARDED = "mail_discarded"
        private const val DELETED = "deleted_letters"
        private fun epoch(row: JSONObject) = if (row.has(EPOCH)) row.getLong(EPOCH) else 0L
        fun isDeleted(row: JSONObject) = row.has(EPOCH) && row.optBoolean("withdrawn")
        fun isDiscarded(row: JSONObject) = row.optBoolean(DISCARDED)
        fun isCollected(row: JSONObject) = !isDiscarded(row) && epoch(row) % 2L == 1L

        // A fresh recipient click creates a unique token. Releasing a collection
        // only advances tokens actually present on that device. A deletion also
        // names the releases it observed, so an earlier failed deletion cannot
        // wake up merely because the reader later uncollects the surviving copy.
        internal const val COLLECTIONS = "mail_collections"
        private const val KEPT = 0
        private const val RELEASED = 1
        private const val REMOVED = 2

        private data class History(
            val legacy: Long, val covered: Boolean, val events: Map<String, Int>
        ) {
            val held get() = legacy % 2L != 0L || events.containsValue(KEPT)
            val deleted get() = covered && events.values.all { it == REMOVED }
            // Keep the prior odd/even projection readable by existing mailboxes.
            // Its numeric order is never evidence that a new token was observed.
            val projection get() = if (held && legacy % 2L == 0L) Math.addExact(legacy, 1L) else legacy

            fun collect() = copy(events = events + (java.util.UUID.randomUUID().toString() to KEPT))

            fun release(): History {
                if (!held) return this
                return History(Math.addExact(projection, 1L), false,
                    events.mapValues { maxOf(it.value, RELEASED) })
            }

            fun remove(): History {
                require(!held)
                return History(legacy, true, events.mapValues { REMOVED })
            }

            fun join(other: History): History {
                val latest = maxOf(legacy, other.legacy)
                val merged = events.toMutableMap()
                for ((id, phase) in other.events) merged[id] = maxOf(merged[id] ?: KEPT, phase)
                return History(latest, (legacy == latest && covered) || (other.legacy == latest && other.covered), merged)
            }

            fun write(row: JSONObject) {
                if (projection != 0L || deleted || row.has(EPOCH)) row.put(EPOCH, projection)
                if (events.isEmpty()) return
                val ids = JSONObject()
                for ((key, value) in events.toSortedMap()) ids.put(key, value)
                row.put(COLLECTIONS, JSONObject().put("legacy", legacy).put("covered", covered).put("events", ids))
            }
        }

        private fun history(row: JSONObject): History {
            if (!row.has(COLLECTIONS)) return History(epoch(row), isDeleted(row), emptyMap())
            val stored = row.getJSONObject(COLLECTIONS)
            require(stored.length() == 3 && stored.get("covered") is Boolean &&
                (stored.get("legacy") is Long || stored.get("legacy") is Int))
            val legacy = stored.getLong("legacy")
            val covered = stored.getBoolean("covered")
            require(legacy >= 0 && (!covered || legacy % 2L == 0L))
            val tokens = stored.getJSONObject("events")
            require(tokens.length() > 0)
            val events = tokens.keys().asSequence().associateWith { id ->
                require(id.length == 36 && java.util.UUID.fromString(id).toString() == id)
                val value = tokens.get(id)
                require((value is Int || value is Long) && tokens.getLong(id) in KEPT.toLong()..REMOVED.toLong())
                tokens.getInt(id)
            }
            val result = History(legacy, covered, events)
            require(row.has(EPOCH) && !row.getBoolean("self") && result.projection == epoch(row) &&
                result.deleted == isDeleted(row) && (!isDiscarded(row) || !result.held))
            return result
        }

        fun sameHistory(a: JSONObject, b: JSONObject) = history(a) == history(b)

        // A sent draft changes its sent-at timestamp. Carry only its fingerprint through
        // deletion, so an offline rewrite is distinguishable even without a common base.
        fun draftFingerprint(row: JSONObject): String {
            require(row.getString("kind") == "draft")
            val fields = JSONArray()
            for (name in row.keys().asSequence().sorted()) {
                if (name != "notify_receipts") fields.put(name).put(row.get(name))
            }
            return MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }

        // The immutable envelope excludes openings, contributions, user editions and
        // transport receipts. It survives a conflict re-key and a pre-delivery-ID peer.
        private val envelopeFields = listOf("kind", "creator", "self", "created_at", "at", "secret",
            "title", "body", "media", "signature", "stationery", "reply_to", "trigger", "key")

        fun envelope(row: JSONObject): String? {
            if (!row.has("body")) return row.optString("envelope_hash").takeIf { it.isNotEmpty() }
            val content = JSONArray()
            for (key in envelopeFields) if (row.has(key)) content.put(key).put(row.get(key))
            return MessageDigest.getInstance("SHA-256").digest(content.toString().toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }

        fun distinctDeliveries(a: JSONObject, b: JSONObject): Boolean {
            if (!a.has("kind") || !b.has("kind") || a.optString("kind") == "draft" || b.optString("kind") == "draft")
                return false
            if (a.getString("creator") != b.getString("creator")) return false
            if (a.getString("kind") != b.getString("kind") || a.getBoolean("self") != b.getBoolean("self") ||
                a.getLong("created_at") != b.getLong("created_at")) return true
            for (key in listOf("delivery_id", "draft_source"))
                if (a.has(key) && b.has(key) && a.getString(key) != b.getString(key)) return true
            val left = envelope(a)
            val right = envelope(b)
            return left != null && right != null && left != right
        }

        private fun deleted(row: JSONObject, state: History = history(row).remove()) = JSONObject().put("id", row.getString("id"))
            .put("kind", "letter").put("creator", row.getString("creator"))
            .put("self", row.getBoolean("self")).put("created_at", row.getLong("created_at"))
            .put(EPOCH, epoch(row)).put("withdrawn", true)
            .also {
                state.write(it)
                if (isDiscarded(row)) it.put(DISCARDED, true)
                if (row.has("draft_source")) it.put("draft_source", row.getString("draft_source"))
                if (row.has("delivery_id")) it.put("delivery_id", row.getString("delivery_id"))
                envelope(row)?.let { hash -> it.put("envelope_hash", hash) }
            }

        internal fun validate(row: JSONObject) {
            if (row.has("delivery_id")) {
                val delivery = row.getString("delivery_id")
                require(row.optString("kind") in setOf("letter", "capsule", "question", "egg") &&
                    java.util.UUID.fromString(delivery).toString() == delivery)
            }
            if (row.has("envelope_hash")) require(!row.has("body") && row.optString("kind") == "letter" &&
                Regex("[0-9a-f]{64}").matches(row.getString("envelope_hash")))
            if (row.has("draft_source")) require(row.optString("kind") == "letter" &&
                Regex("[0-9a-f]{64}").matches(row.getString("draft_source")))
            if (!row.has(EPOCH) && !row.has(DISCARDED) && !row.has(COLLECTIONS)) return
            require(row.getString("kind") == "letter")
            val sender = SurpriseSide.valueOf(row.getString("creator"))
            val recipient = if (sender == SurpriseSide.USER) SurpriseSide.ASSISTANT else SurpriseSide.USER
            require(!row.has(EPOCH) || row.get(EPOCH) is Long || row.get(EPOCH) is Int)
            require(!row.has(DISCARDED) || row.get(DISCARDED) == true)
            require(epoch(row) >= 0)
            if (row.has(COLLECTIONS)) history(row)
            if (row.optBoolean("withdrawn")) {
                val allowed = deleted(row)
                require(isDeleted(row) && epoch(row) % 2L == 0L &&
                    row.length() == allowed.length() && row.keys().asSequence().all { allowed.has(it) })
            } else {
                require(!row.getBoolean("self"))
                require(epoch(row) == 0L || row.optBoolean("opened_$recipient"))
            }
        }

        /** Keep the legacy withdrawn string array exclusively for the original cancel operation. */
        fun retire(data: JSONObject, index: Int) {
            val items = data.getJSONArray("items")
            val row = items.getJSONObject(index)
            require(isDeleted(row))
            val removed = data.optJSONArray(DELETED) ?: JSONArray()
            data.put(DELETED, removed.put(row))
            items.remove(index)
        }

        /**
         * Null delegates to +442 for ordinary rows, drafts and old withdrawals.
         * For two live rows the replica still unions opening and notice receipts.
         */
        fun merge(local: JSONObject, remote: JSONObject): JSONObject? {
            require(local.getString("id") == remote.getString("id"))
            validate(local)
            validate(remote)
            if (listOf(local, remote).none { it.has(EPOCH) || it.has(DISCARDED) }) return null
            require(!distinctDeliveries(local, remote)) { "不能将不同投递的状态合并。" }
            val gone = listOf(local, remote).filter(::isDeleted).maxWithOrNull(
                compareBy<JSONObject> { epoch(it) }.thenBy { it.has("delivery_id") }.thenBy { it.has("envelope_hash") })
            if (local.optString("kind") != "letter" || remote.optString("kind") != "letter") {
                // An older draft with the same ID must not undo a sent letter's deletion.
                if (gone != null) return deleted(gone)
                val live = if (local.has(EPOCH) || local.has(DISCARDED)) local else remote
                val other = if (live === local) remote else local
                if (other.optBoolean("withdrawn") && isDiscarded(live) && epoch(live) == 0L &&
                    !live.optBoolean("opened_USER") && !live.optBoolean("opened_ASSISTANT")) return deleted(live)
                return null
            }
            require(local.getString("creator") == remote.getString("creator") &&
                local.getBoolean("self") == remote.getBoolean("self") &&
                local.getLong("created_at") == remote.getLong("created_at")) { "信件归属或原件冲突。" }
            val discarded = isDiscarded(local) || isDiscarded(remote)
            val joined = history(local).join(history(remote))
            // Permanent recipient discard is distinct from an ordinary release.
            val effective = if (discarded) joined.release() else joined
            val selected = if (effective.deleted) deleted(gone ?: remote, effective)
                else JSONObject((if (isDeleted(remote)) local else remote).toString())
            if (!effective.deleted) effective.write(selected)
            if (discarded) selected.put(DISCARDED, true)
            if (effective.deleted) return selected
            for (side in SurpriseSide.values()) {
                if (local.optBoolean("opened_$side")) selected.put("opened_$side", true)
            }
            return selected
        }
    }
}
