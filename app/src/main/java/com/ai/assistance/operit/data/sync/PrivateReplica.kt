package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.SubjectStateBoundary
import com.ai.assistance.operit.core.companion.SurpriseMedia
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Host-only channel. Never go through tool views (which intentionally omit sealed text),
 * create a second send/open event, or put these rows in a public study or calendar record. */
internal class PrivateReplica(
    private val context: Context,
    private val role: String,
    private val client: CompanionWire,
    @Suppress("UNUSED_PARAMETER") first: Boolean
) : CompanionSource {
    override val domain = "private"
    private val store = CompanionStore(context)
    private val state = SubjectStateBoundary.scope(role, "internal-state")
    private val archive = store.syncArchive(role)
    private val box = "surprises:$role"
    private val media = SurpriseMedia(context, role)
    private val ticket = Regex("[sm]-[a-f0-9-]{36}(-[a-f0-9-]{36})?")
    private val sha = Regex("[0-9a-f]{64}")

    private fun host() = check(AssistantScope.callerId() == null)
    private fun id(key: String): String {
        host()
        val id = key.substringAfter(':', "")
        when (key.substringBefore(':')) {
            "mail", "writing" -> require(UUID.fromString(id).toString() == id)
            "sealed" -> require(ticket.matches(id))
            else -> error("invalid_private_key")
        }
        return id
    }

    override fun generation() = CompanionStore.privateChanges.get()

    // Index once per local document change, rather than rereading all letters per key.
    private var indexedAt = -1L
    private var indexed = emptyMap<String, JSONObject>()
    private fun mailbox(): Map<String, JSONObject> {
        val revision = generation()
        if (indexedAt != revision) {
            indexed = index(store.read(box))
            indexedAt = revision
        }
        return indexed
    }

    private fun index(data: JSONObject): Map<String, JSONObject> = buildMap {
        for (row in data.rows("items")) put(row.getString("id"), row)
        data.optJSONArray("withdrawn")?.let { withdrawn ->
            for (i in 0 until withdrawn.length()) {
                val id = withdrawn.getString(i)
                put(id, JSONObject().put("id", id).put("withdrawn", true))
            }
        }
    }

    override fun keys(): List<String> = buildList {
        host()
        // The shared role lock ensures the private revision cannot be observed before
        // the reservation transaction commits (or rolls back).
        addAll(store.syncLocked(state) { archive.sealedKeys() })
        for (id in mailbox().keys) add("mail:$id")
        for (book in store.read("study-index:$role").rows("books")) add("writing:" + book.getString("id"))
    }

    override fun read(key: String): JSONObject? {
        val id = id(key)
        return when {
            key.startsWith("sealed:") -> store.syncLocked(state) { archive.sealedRow(id) }
            key.startsWith("mail:") -> mailbox()[id]?.let { JSONObject(it.toString()) }
            else -> store.read("author-notes:$role:$id").takeIf { it.has("entries") }
        }
    }

    override fun rescan() { indexedAt = -1L }
    override fun close() {
        indexed = emptyMap()
        archive.close()
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        val id = id(key)
        requireNotNull(row)
        when {
            key.startsWith("sealed:") -> store.activityTransaction(role) { it.acceptSealed(id, expected, row) }
            key.startsWith("mail:") -> applyLetter(id, expected, row)
            else -> store.update("author-notes:$role:$id") { data ->
                check(data.takeIf { it.has("entries") }?.toString() == expected) { "companion_changed_locally" }
                data.put("entries", row.getJSONArray("entries"))
            }
        }
    }

    private fun applyLetter(id: String, expected: String?, incoming: JSONObject) = store.syncLocked(box) {
        require(incoming.getString("id") == id)
        var discarded = emptySet<String>()
        store.update(box) { data ->
            val before = index(data)
            val old = before[id]
            check(old?.toString() == expected) { "companion_changed_locally" }
            val letters = before.toMutableMap()
            val row = JSONObject(incoming.toString())
            // A genuine concurrent draft edit survives privately. It is never sent for the author.
            (row.remove("_recover") as? JSONObject)?.let { draft ->
                val copy = UUID.nameUUIDFromBytes(("draft:" + draft.toString()).toByteArray()).toString()
                if (copy !in letters) letters[copy] = draft.put("id", copy)
            }
            for (ref in row.attachments()) media.file(ref)
            letters[id] = row
            val (removed, active) = letters.values.partition { it.optBoolean("withdrawn") }
            data.put("items", JSONArray(active.sortedBy { it.getLong("created_at") }))
            data.put("withdrawn", JSONArray(removed.map { it.getString("id") }))
            if (old != null) discarded = old.attachments() - active.flatMap { it.attachments() }.toSet()
        }
        // Only after a successful commit and only for files with no remaining reference.
        for (ref in discarded) media.discard(ref)
    }

    private fun JSONObject.attachments(): Set<String> = buildSet {
        if (has("media")) add(getString("media"))
        for (part in rows("parts")) if (part.has("media")) add(part.getString("media"))
    }

    private fun digest(file: File): String {
        require(file.length() in 1L..(10L shl 20))
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val block = ByteArray(65536)
            while (true) {
                val size = stream.read(block)
                if (size < 0) break
                hash.update(block, 0, size)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    override suspend fun pack(key: String, row: JSONObject): JSONObject {
        val id = id(key)
        if (!key.startsWith("mail:")) return row
        require(row.getString("id") == id)
        val files = JSONObject()
        for (ref in row.attachments()) {
            val file = media.file(ref)
            val hash = digest(file)
            client.upload(hash, file)
            files.put(ref, JSONObject().put("name", file.name).put("sha", hash))
        }
        return JSONObject().put("letter", row).put("media", files)
    }

    override suspend fun unpack(key: String, row: JSONObject): JSONObject {
        val id = id(key)
        if (!key.startsWith("mail:")) return row
        val letter = row.getJSONObject("letter")
        require(letter.getString("id") == id && !letter.has("_recover"))
        val files = row.getJSONObject("media")
        val refs = letter.attachments()
        require(files.length() == refs.size)
        for (ref in refs) {
            val entry = files.getJSONObject(ref)
            val name = entry.getString("name")
            val hash = entry.getString("sha")
            require(sha.matches(hash))
            val existing = media.existing(ref)
            if (existing != null) {
                check(existing.name == name && digest(existing) == hash) { "surprise_media_conflict" }
                continue
            }
            val tmp = File.createTempFile("surprise-", ".tmp", context.cacheDir)
            try {
                client.download(hash, tmp)
                check(digest(tmp) == hash) { "surprise_media_integrity" }
                store.syncLocked(box) { media.install(ref, name, tmp) }
            } finally { tmp.delete() }
        }
        return letter
    }

    override fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result {
        id(key)
        if (local == null || remote == null || local.toString() == remote.toString()) {
            return CompanionMerge.merge(key, base, local, remote)
        }
        if (key.startsWith("writing:")) {
            // Journals are append-only. Equal operation ids are retries unless the
            // actual writing differs, in which case keep both under stable ids.
            val entries = linkedMapOf<String, JSONObject>()
            for (item in remote.rows("entries") + local.rows("entries")) {
                val op = item.getString("operation_id")
                val prior = entries[op]
                if (prior == null) entries[op] = item
                else if (!sameExcept(prior, item, setOf("at"))) {
                    val copy = signature(item.toString())
                    if (copy !in entries) entries[copy] = JSONObject(item.toString()).put("operation_id", copy)
                }
            }
            val ordered = entries.values.sortedBy { it.getLong("at") }
            return CompanionMerge.Result(JSONObject().put("entries", JSONArray(ordered)), false)
        }
        if (key.startsWith("sealed:")) {
            // An edit is always a fresh key; a retired ticket can never be restored.
            if (local.getString("body").isEmpty()) return CompanionMerge.Result(local, false)
            if (remote.getString("body").isEmpty()) return CompanionMerge.Result(remote, false)
            return CompanionMerge.merge(key, base, local, remote)
        }

        if (local.optBoolean("withdrawn") || remote.optBoolean("withdrawn")) {
            val live = if (local.optBoolean("withdrawn")) remote else local
            val gone = if (local.optBoolean("withdrawn")) local else remote
            // Match the mailbox's canCancel rule even for simultaneous offline actions.
            val committed = live.optBoolean("opened_USER") || live.optBoolean("opened_ASSISTANT") ||
                live.rows("parts").any { it.getString("by") != live.getString("creator") }
            return CompanionMerge.Result(if (committed) live else gone, false)
        }
        if (local.toString() == base?.toString()) return CompanionMerge.Result(remote, false)
        if (remote.toString() == base?.toString()) return CompanionMerge.Result(local, false)
        if (!sameExcept(local, remote, setOf("opened_USER", "opened_ASSISTANT", "fired_at", "parts"))) {
            // Never attach an opening receipt or contribution to a different payload.
            val (winner, other) = if (remote.getString("kind") == "draft" && local.getString("kind") != "draft")
                local to remote else remote to local
            val result = JSONObject(winner.toString())
            if (other.getString("kind") == "draft") result.put("_recover", other)
            return CompanionMerge.Result(result, true)
        }
        val merged = JSONObject(remote.toString())
        for (field in listOf("opened_USER", "opened_ASSISTANT")) if (local.optBoolean(field)) merged.put(field, true)
        if (local.has("fired_at")) merged.put("fired_at", minOf(local.getLong("fired_at"), remote.optLong("fired_at", Long.MAX_VALUE)))
        // Legacy contributions formed an immutable ordered prefix. New ones have
        // independent ids so two identical, intentional contributions are not lost.
        val parts = linkedMapOf<String, JSONObject>()
        for (letter in listOf(remote, local)) letter.rows("parts").forEachIndexed { i, part ->
            val partId = part.optString("part_id", "$i-" + signature(part.toString()))
            parts[partId] = part
        }
        merged.put("parts", JSONArray(parts.values.toList()))
        return CompanionMerge.Result(merged, false)
    }

    private fun sameExcept(a: JSONObject, b: JSONObject, skip: Set<String>) =
        (a.keys().asSequence().toSet() + b.keys().asSequence().toSet()).all { it in skip || a.opt(it) == b.opt(it) }

    private fun JSONObject.rows(field: String): List<JSONObject> {
        val array = optJSONArray(field) ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }
}
