package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.sync.LetterReplicaMerge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Per-role, same-install protection against restoring an older raw mailbox. Called under
 * the surprises lock. No message, attachment, notice, edit or private draft is copied here. */
internal class LetterReceipts(directory: File, role: String) {
    private val owner = StudyRemoval.revision(JSONObject().put("mailbox", role))
    private val file = File(directory, "letter-receipts/$owner.json")

    private fun rows(data: JSONObject, key: String): List<JSONObject> {
        if (!data.has(key)) return emptyList()
        val array = data.getJSONArray(key)
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    // Bind collection/open evidence to the original immutable envelope. A restored
    // same-ID replacement must never inherit access to a sealed letter.
    private fun fingerprint(row: JSONObject): String {
        val fields = JSONObject()
        for (key in row.keys()) if (key !in mutable) fields.put(key, row.get(key))
        return StudyRemoval.revision(fields)
    }

    private fun matches(a: JSONObject, b: JSONObject) = a.getString("creator") == b.getString("creator") &&
        a.getBoolean("self") == b.getBoolean("self") && a.getLong("created_at") == b.getLong("created_at")

    // The attribution tuple is the minimum required to regenerate a valid sync tombstone.
    private fun receipt(row: JSONObject, digest: String?): JSONObject {
        LetterDisposition.validate(row)
        val mark = JSONObject().put("kind", "letter").put("id", row.getString("id"))
            .put("creator", SurpriseSide.valueOf(row.getString("creator")).name)
            .put("self", row.getBoolean("self")).put("created_at", row.getLong("created_at"))
            .put("mail_epoch", row.optLong("mail_epoch"))
        if (row.has(LetterDisposition.COLLECTIONS)) mark.put(LetterDisposition.COLLECTIONS,
            JSONObject(row.getJSONObject(LetterDisposition.COLLECTIONS).toString()))
        if (LetterDisposition.isDiscarded(row)) mark.put("mail_discarded", true)
        if (LetterDisposition.isDeleted(row)) mark.put("withdrawn", true)
        if (row.has("draft_source")) mark.put("draft_source", row.getString("draft_source"))
        if (row.has("delivery_id")) mark.put("delivery_id", row.getString("delivery_id"))
        LetterDisposition.envelope(row)?.let { mark.put("envelope_hash", it) }
        return JSONObject().put("mark", mark).put("digest", digest)
    }

    private fun marker(saved: JSONObject, id: String): JSONObject {
        val mark = JSONObject(saved.getJSONObject("mark").toString())
        require(mark.getString("id") == id && mark.getString("kind") == "letter")
        if (!LetterDisposition.isDeleted(mark) && mark.getLong("mail_epoch") > 0) {
            // Only an already-opened recipient can advance the collection epoch.
            val side = if (mark.getString("creator") == "USER") "ASSISTANT" else "USER"
            mark.put("opened_$side", true)
        }
        LetterDisposition.validate(mark)
        return mark
    }

    /** Returns true only when the mailbox itself needs repair. Load the previous
     * envelope lazily on a first deletion, before AtomicFile replaces its bytes. */
    fun reconcile(data: JSONObject, previous: (() -> JSONObject)? = null): Boolean {
        val records = if (file.exists()) JSONObject(file.readText()).also {
            require(it.getString("owner") == owner)
        }.getJSONObject("records") else JSONObject()
        val items = rows(data, "items")
        val deleted = rows(data, "deleted_letters")
        require(deleted.all { LetterDisposition.isDeleted(it) && !it.has("_recover") })
        val before by lazy { previous?.invoke()?.let { rows(it, "items").associateBy { row -> row.getString("id") } } }
        val active = JSONArray()
        val gone = JSONArray()
        val used = hashSetOf<String>()
        val cancelled = if (data.has("withdrawn")) data.getJSONArray("withdrawn") else JSONArray()
        val retained = JSONArray()
        for (i in 0 until cancelled.length()) {
            val id = cancelled.getString(i)
            val mark = records.optJSONObject(id)?.let { marker(it, id) }
            // As in replica merge, a legacy cancellation cannot beat an actual opening.
            // Keep every unrelated cancellation and never translate one into a deletion.
            if (mark != null && (LetterDisposition.isDeleted(mark) || mark.optLong("mail_epoch") > 0)) continue
            retained.put(id)
            used.add(id)
        }
        val all = linkedMapOf<String, JSONObject>()
        for (row in items + deleted) {
            val id = row.getString("id")
            require(id !in used && all.put(id, row) == null) { "信件编号重复。" }
        }
        var updated = false
        var repaired = retained.length() != cancelled.length()
        // A peer or old raw backup can put two independent sends at the same
        // original draft address. Re-key the disposition together with its delivery.
        for ((id, row) in all.toMap()) {
            val saved = records.optJSONObject(id) ?: continue
            val old = marker(saved, id)
            if (!LetterDisposition.distinctDeliveries(old, row) ||
                (old.optString("kind") == row.optString("kind") &&
                    listOf(old, row).none { it.has("delivery_id") || it.has("draft_source") })) continue
            val priorId = LetterReplicaMerge.forkId(id, old)
            val moved = all[priorId]
            if (moved != null && !LetterDisposition.distinctDeliveries(old, moved) &&
                moved.optString("kind") == "letter" && moved.getString("creator") == old.getString("creator")) {
                // The split was committed by the replica in this very write.
                records.remove(id)
                val relocated = old.put("id", priorId)
                val existing = records.optJSONObject(priorId)
                val disposition = if (existing == null) relocated else
                    checkNotNull(LetterDisposition.merge(marker(existing, priorId), relocated))
                records.put(priorId, receipt(disposition, existing?.optString("digest")?.takeIf { it.isNotBlank() }))
                updated = true
            } else {
                // A restored mailbox may only have the other send. Never feed
                // that envelope through a deletion or opening meant for this one.
                all.remove(id)
                if (LetterReplicaMerge.forkId(id, row) !in used)
                    LetterReplicaMerge.installFork(all, id, row)
                repaired = true
            }
        }
        used.addAll(all.keys)
        for (row in all.values) {
            val id = row.getString("id")
            val saved = records.optJSONObject(id)
            val old = saved?.let { marker(it, id) }
            val removed = LetterDisposition.isDeleted(row)
            val draft = row.optString("kind") == "draft"
            if (draft && old != null && row.getString("creator") == old.getString("creator")) {
                // A sent draft changes timestamps. Only an exact draft fingerprint
                // proves there was no independent edit. Never manufacture a new send.
                val hash = LetterDisposition.draftFingerprint(row)
                if (old.optString("draft_source") != hash || !LetterDisposition.isDeleted(old)) {
                    var attempt = 0
                    while (true) {
                        val seed = if (attempt == 0) "draft:$hash" else "draft:$hash:$attempt"
                        val copy = UUID.nameUUIDFromBytes(seed.toByteArray()).toString()
                        if (records.has(copy)) break // already sent and disposed of
                        val recovered = JSONObject(row.toString()).put("id", copy)
                        if (used.add(copy)) {
                            active.put(recovered)
                            break
                        }
                        val existing = items.firstOrNull { it.getString("id") == copy } ?: break // cancelled
                        if (StudyRemoval.revision(existing) == StudyRemoval.revision(recovered)) break
                        attempt++
                    }
                }
                if (LetterDisposition.isDeleted(old)) gone.put(old)
                repaired = true
                continue
            }
            if (row.optString("kind") != "letter" ||
                (old == null && !row.has("mail_epoch") && !row.has(LetterDisposition.COLLECTIONS) &&
                    !LetterDisposition.isDiscarded(row))) {
                active.put(row)
                continue
            }
            LetterDisposition.validate(row)
            val priorDigest = saved?.optString("digest")?.takeIf { it.isNotEmpty() }
            val target = if (removed) gone else active
            if (old != null) {
                if (!matches(old, row) || (old.has("draft_source") && row.has("draft_source") &&
                        old.getString("draft_source") != row.getString("draft_source")) ||
                    (LetterDisposition.sameHistory(old, row) &&
                        LetterDisposition.isDeleted(old) == removed &&
                        LetterDisposition.isDiscarded(old) == LetterDisposition.isDiscarded(row)) ||
                    (!removed && priorDigest != null && priorDigest != fingerprint(row))) {
                    target.put(row)
                    continue
                }
            }
            val resolved = when {
                old == null -> row
                removed || LetterDisposition.isDeleted(old) -> LetterReplicaMerge.merge(id, null, old, row).value
                else -> checkNotNull(LetterDisposition.merge(old, row))
            }
            val isGone = LetterDisposition.isDeleted(resolved)
            if (isGone) gone.put(resolved)
            // An older tombstone may lose to a collection or its later release.
            // Without the real letter, wait for a peer. Never publish a bodyless stub.
            else if (!removed) active.put(resolved)
            if (old != null && (removed != isGone ||
                    !LetterDisposition.sameHistory(resolved, row) ||
                    LetterDisposition.isDiscarded(resolved) != LetterDisposition.isDiscarded(row))) repaired = true
            val digest = priorDigest ?: when {
                !removed -> fingerprint(row)
                else -> before?.get(id)?.takeIf { it.optString("kind") == "letter" && matches(row, it) }?.let(::fingerprint)
            }
            records.put(id, receipt(resolved, digest))
            updated = true
        }
        // A snapshot may predate the original delivery altogether.
        for (id in records.keys()) if (id !in used) {
            val mark = marker(records.getJSONObject(id), id)
            if (LetterDisposition.isDeleted(mark)) {
                gone.put(mark)
                repaired = true
            }
        }
        if (updated) save(JSONObject().put("owner", owner).put("records", records))
        if (repaired) {
            if (retained.length() != cancelled.length()) data.put("withdrawn", retained)
            data.put("items", active)
            if (gone.length() == 0) data.remove("deleted_letters") else data.put("deleted_letters", gone)
        }
        return repaired
    }

    private fun save(snapshot: JSONObject) {
        val parent = requireNotNull(file.parentFile)
        check(parent.mkdirs() || parent.isDirectory)
        val tmp = File.createTempFile("mail", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { it.write(snapshot.toString().toByteArray()); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp.toPath()) }
    }

    private companion object {
        val mutable = setOf("opened_USER", "opened_ASSISTANT", "notify_receipts", "fired_at",
            "mail_epoch", "mail_discarded", LetterDisposition.COLLECTIONS, "draft_source", "delivery_id", LetterYears.EDITIONS)
    }
}
