package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.core.companion.CalendarRecovery
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.EstablishedWindowReceipt
import com.ai.assistance.operit.core.companion.PrivateTime
import com.ai.assistance.operit.core.companion.PrivateTimePolicy
import com.ai.assistance.operit.core.companion.StudyStore
import com.ai.assistance.operit.core.companion.SubjectStateBoundary
import com.ai.assistance.operit.core.memory.DailyMemorySettings
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import org.json.JSONObject

internal interface CompanionSource {
    val domain: String
    fun generation(): Long
    fun keys(): List<String>
    fun read(key: String): JSONObject?
    suspend fun apply(key: String, expected: String?, row: JSONObject?)
    suspend fun pack(key: String, row: JSONObject): JSONObject = row
    suspend fun unpack(key: String, row: JSONObject): JSONObject = row
    // Resolve conflicts before installing attachments. Only a surviving envelope needs its files.
    suspend fun applyIncoming(key: String, expected: String?, row: JSONObject?, packet: JSONObject?) =
        apply(key, expected, row)
    fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result =
        CompanionMerge.merge(key, base, local, remote)
    fun rescan() {}
    fun close() {}
}

internal class StudySource(context: Context, private val role: String,
                           private val pair: ReplicaPair? = null) : CompanionSource {
    override val domain = "study"
    private val store = CompanionStore(context)
    private val study = StudyStore(context, role)
    private val removals = com.ai.assistance.operit.core.companion.RoomRemovals(context, role)
    fun receiveRemovals(rows: org.json.JSONArray) = removals.receive(rows)
    private val idPattern = Regex("[a-f0-9-]{36}")

    private fun scope(key: String): String {
        val parts = key.split(':')
        require(parts.drop(1).all(idPattern::matches))
        return when {
            parts.size == 2 && parts[0] == "book" -> "study-book:$role:${parts[1]}"
            parts.size == 3 && parts[0] == "chapter" -> "study-chapter:$role:${parts[1]}:${parts[2]}"
            else -> error("invalid_study_key")
        }
    }

    private fun versions(book: JSONObject): List<String> = buildList {
        val chapters = book.getJSONArray("chapters")
        for (i in 0 until chapters.length()) {
            val c = chapters.getJSONObject(i)
            val history = c.getJSONArray("history")
            for (j in 0 until history.length()) add(history.getString(j))
            add(c.getString("version"))
        }
    }

    fun committed(book: JSONObject, exists: (String) -> Boolean) =
        versions(book).all { exists("chapter:" + book.getString("id") + ":" + it) }

    override fun generation() = CompanionStore.studyChanges.get()

    override fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result {
        val decision = CompanionMerge.merge(key, base, local, remote)
        if (!key.startsWith("book:")) return decision
        val retained = StudyContinuity.preserve(decision, local, remote)
        val merged = requireNotNull(retained.value)
        val live = study.mergeManifest(merged, *listOfNotNull(local, remote).toTypedArray())
        return CompanionMerge.Result(live, retained.preserve)
    }

    override fun keys(): List<String> = buildList {
        add("settings")
        val index = store.read("study-index:$role").optJSONArray("books") ?: return@buildList
        for (i in 0 until index.length()) {
            val id = index.getJSONObject(i).getString("id")
            // Bodies are committed before the corresponding manifest on both sides.
            for (version in versions(study.manifest(id))) add("chapter:$id:$version")
            add("book:$id")
        }
    }

    override fun read(key: String) = if (key == "settings") JSONObject().put("auto", study.autoAnnotationReplies()).apply {
            pair?.let { put("replicas_v1", it.flags) }
            removals.export().let { if (it.length() != 0) put("room_removals_v1", it) }
        }
        else if (key.startsWith("book:")) {
            scope(key)
            study.manifest(key.substringAfter(':')).takeIf { it.length() != 0 }
        } else store.read(scope(key)).takeIf { it.length() != 0 }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        requireNotNull(row)
        if (key == "settings") {
            pair?.observe(row.optInt("replicas_v1"))
            study.receiveAnnotationSetting(JSONObject(requireNotNull(expected)).getBoolean("auto"), row.getBoolean("auto"))
            row.optJSONArray("room_removals_v1")?.let(removals::receive)
            return
        }
        val target = scope(key)
        val book = key.startsWith("book:")
        val id = key.substringAfter(':').substringBefore(':')
        if (book) {
            require(row.getString("id") == id && row.has("title"))
            row.getJSONArray("notes")
            row.getJSONArray("events")
            for (version in versions(row)) {
                val part = requireNotNull(read("chapter:$id:$version"))
                require(part.getString("version") == version && part.has("text"))
            }
        } else {
            require(row.getString("version") == key.substringAfterLast(':') && row.has("text"))
        }
        store.syncLocked(target) {
            val old = read(key)?.toString()
            check(old == expected) { "companion_changed_locally" }
            if (old != row.toString()) {
                // Transferred phones can have the same immutable body with different local image paths.
                // The ledger preserves any differing local copy before replacing this file.
                if (!book && old != null) {
                    val original = JSONObject(old)
                    require(original.getString("id") == row.getString("id") &&
                        original.getString("text") == row.getString("text") &&
                        original.optString("title") == row.optString("title")) { "章节原件不同，请核对版本" }
                }
                if (book) study.rememberManifest(row)
                store.update(target) { current -> current.replaceFields(row) }
            }
        }
        if (book) study.receivedBook(id)
    }
}

private fun JSONObject.replaceFields(source: JSONObject) {
    keys().asSequence().toList().forEach { remove(it) }
    source.keys().forEach { put(it, source.get(it)) }
}

/** Only user-visible records cross the binding. No runtime tickets, queued tool invocations,
 * assistant grants, setup credentials or device-specific UI switches are replicated. */
internal class SubjectSource(private val context: Context, private val role: String, override val domain: String,
                             private val runner: Boolean? = null) : CompanionSource {
    private val store = CompanionStore(context)
    private val archive = store.syncArchive(role)
    override fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?) =
        CompanionMerge.merge(key, base, local, remote, runner)
    private val calendar = domain == "calendar"
    private val kinds = if (calendar) setOf("private_time_config", "private_time_plan", "private_time_sleep",
        "private_time_essence", "calendar_repeats", "calendar_comment", "calendar_comment_pending",
        "calendar_failure", "activity", "activity_part", "activity_contact", "waking_note")
    else setOf("thought", "thought_meta", "inner_read", "episode", "focus", "experience_link", "union",
        "decision", "feedback", "inner_record", "inner_pending", "inner_index", "inner_family", "foundation_change",
        "inner_time", "attention_index", "experience", "direction", "rest", "dream", "dream_understanding")
    private val documents = if (calendar) emptyList() else listOf("internal-state", "thoughts", "attention")
    private val localFields = setOf(SubjectStateBoundary.FIELD, "category_commit", "archived_event_sequence",
        "archived_contacts", "material_query_cursor")
    private val deliveryFields = listOf("pending_notice", "pending_invitation")

    private var since = -1L
    private var documentRevision = -1L
    override fun generation() = archive.syncRevision() + if (calendar) 0L else CompanionStore.stateChanges.get()

    override fun keys(): List<String> {
        val now = archive.syncRevision()
        val docs = CompanionStore.stateChanges.get()
        val rows = archive.syncKeys(kinds, since)
        val keys = if (docs == documentRevision) rows else rows + documents
        since = now
        documentRevision = docs
        return keys
    }

    override fun rescan() {
        since = -1L
        documentRevision = -1L
    }

    private fun project(data: JSONObject): JSONObject? {
        for (field in localFields) data.remove(field)
        return data.takeIf { it.length() != 0 }
    }

    // These fields hold executable prompts, not the shared appointment or its
    // manual resume request. Never echo a queue imported from an older peer.
    private fun projectRow(key: String, row: JSONObject): JSONObject {
        if (key.startsWith("private_time_plan:")) for (field in deliveryFields) row.remove(field)
        return row
    }

    override suspend fun unpack(key: String, row: JSONObject): JSONObject = projectRow(key, row)

    override fun read(key: String): JSONObject? {
        if (key in documents) {
            val data = store.read(SubjectStateBoundary.scope(role, key))
            if (key == "internal-state") EstablishedWindowReceipt.projectForSync(data)
            return project(data)
        }
        val kind = key.substringBefore(':')
        require(kind in kinds && ':' in key)
        return archive.categoryRow(kind, key.substringAfter(':'))?.let { projectRow(key, it) }
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        requireNotNull(row)
        val kind = key.substringBefore(':')
        require(key in documents || (kind in kinds && ':' in key))
        val scope = SubjectStateBoundary.scope(role, if (key in documents) key else "internal-state")
        store.syncLocked(scope) {
            if (key in documents) {
                require(localFields.none(row::has))
                check(read(key)?.toString() == expected) { "companion_changed_locally" }
                store.updateSubject(role, key, "dual_phone_sync") { data ->
                    data.keys().asSequence().filterNot { it in localFields }.toList().forEach { data.remove(it) }
                    row.keys().forEach { data.put(it, row.get(it)) }
                }
            } else {
                val id = key.substringAfter(':')
                if (kind == "private_time_plan") {
                    require(row.getString("date") == id)
                    val saved = projectRow(key, JSONObject(row.toString()))
                    val items = saved.getJSONArray("items").let { rows ->
                        (0 until rows.length()).map { rows.getJSONObject(it) }
                    }
                    PrivateTimePolicy.validateCapacity(items)
                    // Compare the same projection that was read before the network
                    // round trip, but CAS the complete row including local delivery.
                    val previous = archive.categoryRow(kind, id)
                    val original = previous?.toString()
                    for (field in deliveryFields) {
                        val pending = previous?.optJSONObject(field) ?: continue
                        val slot = items.firstOrNull { it.optString("id") == pending.optString("slot_id") } ?: continue
                        if (!slot.optBoolean("locked") && slot.optString("status") in setOf("planned", "working"))
                            saved.put(field, pending)
                    }
                    check(previous?.let { projectRow(key, it).toString() } == expected) { "companion_changed_locally" }
                    archive.receiveCurrent(kind, id, original, saved) {
                        if (runner == true) CalendarRecovery(context).receivePlan(archive, saved)
                    }
                } else archive.receiveCurrent(kind, id, expected, row)
                if (kind == "private_time_config") PrivateTime(context).invalidate(role)
                if (kind == "private_time_plan") PrivateTime(context).invalidate(role, id)
            }
        }
    }

    override fun close() = archive.close()
}

/** Replicate the route, hour and pool choice. The daily protocol remains the sole writer of its records,
 * draft versions, evidence, leases and imports. Never copy device identifiers or API settings. */
internal class DailySource(private val context: Context, private val role: String) : CompanionSource {
    override val domain = "daily"
    private val store by lazy { DailyMemoryStore(context) }
    override fun generation() = read("route")?.toString()?.hashCode()?.toLong() ?: 0L
    override fun keys() = listOf("route")
    override fun read(key: String): JSONObject? {
        require(key == "route")
        val config = store.config(role) ?: return null
        val route = JSONObject().put("enabled", config.getInt("enabled") == 1).put("hour", config.getInt("hour"))
        // Keep the established representation until the user actually changes the switch.
        if (config.getLong("pool_changed_at") > 0) route.put("pool", JSONObject()
            .put("enabled", config.getInt("pool_enabled") == 1).put("changed_at", config.getLong("pool_changed_at")))
        return route
    }
    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        requireNotNull(row)
        val hour = row.getInt("hour")
        require(hour in 0..23)
        check(read(key)?.toString() == expected) { "companion_changed_locally" }
        val settings = DailyMemorySettings(context)
        settings.attachReplica(role, hour, row.getBoolean("enabled"), row.optJSONObject("pool"))
    }
}

internal class LegacySource(context: Context, val profile: String) : CompanionSource {
    override val domain = "legacy"
    private val repository = com.ai.assistance.operit.data.repository.MemoryRepository(context, profile)
    private val changes = java.util.concurrent.atomic.AtomicLong()
    private val box = com.ai.assistance.operit.data.db.ObjectBoxManager.get(context, profile)
    private val subscription = box.subscribe().onlyChanges().observer { changes.incrementAndGet() }

    override fun generation() = changes.get()
    override fun merge(key: String, base: JSONObject?, local: JSONObject?, remote: JSONObject?): CompanionMerge.Result {
        // The same ancestor was edited on both phones. A date-only patch must not
        // overwrite a concurrent manual edit or resurrect a deleted note.
        val years = com.ai.assistance.operit.core.chronology.MemoryYearText
        if (years.isLatestCorrection(remote) && base?.toString() != local?.toString() &&
            !years.isLatestCorrection(local)) return CompanionMerge.Result(local, false)
        return CompanionMerge.merge(key, base, local, remote)
    }
    override fun keys() = repository.replicaIds()
    override fun read(key: String) = repository.replicaRead(key)
    override suspend fun apply(key: String, expected: String?, row: JSONObject?) = repository.replicaApply(key, expected, row)
    override fun close() = subscription.cancel()

    companion object {
        suspend fun profile(context: Context, role: String): String? {
            val manager = com.ai.assistance.operit.data.preferences.CharacterCardManager.getInstance(context)
            val retired = DailyMemoryStore(context).config(role)?.getString("legacy_profile")
            val cards = manager.getAllCharacterCards()
            val card = cards.singleOrNull { it.id == role } ?: return null
            val profile = retired ?: card.memoryProfileId ?: return null
            if (profile.isBlank() || profile == "default" || profile.startsWith("daily_")) return null
            if (retired == null && card.memoryProfileBindingMode !=
                com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode.FIXED_PROFILE) return null
            val claims = com.ai.assistance.operit.core.memory.MemorySpaceClaims.refresh(context)
            if (!claims.allows(role, profile)) return null
            if (retired == null && manager.memoryBindings()[role] != profile) return null
            return profile
        }
    }
}
