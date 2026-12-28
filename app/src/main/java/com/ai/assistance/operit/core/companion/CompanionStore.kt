package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.data.preferences.observedSharedPreferences

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Role state belongs to the role, not a provider or the currently visible window. */
class CompanionStore(context: Context) {
    val context: Context = context.applicationContext
    private val root = File(this.context.filesDir, "companion").apply { mkdirs() }
    val preferences = this.context.observedSharedPreferences("companion_options", Context.MODE_PRIVATE)

    // XC settings and receipts are retained only as legacy data; restored flags cannot enable a removed runtime.
    val capabilitiesEnabled get() = preferences.getBoolean("capabilities_enabled", false)
    val proactiveEnabled get() = preferences.getBoolean("proactive_enabled", false)
    val proactiveRole get() = preferences.getString("target_role", null)
    fun scheduleKey(role: String) = "schedule:role:$role"
    val silenceEnabled get() = preferences.getBoolean("silence_enabled", true)
    val silenceSeconds get() = preferences.getInt("silence_seconds", 12).coerceIn(5, 120)
    val proactiveMinutes get() = preferences.getInt("proactive_minutes", 15).coerceIn(1, 240)

    fun scope(chatId: String, roleId: String?): String =
        if (roleId.isNullOrBlank()) "chat:$chatId" else "role:$roleId"

    private fun key(scope: String): String = MessageDigest.getInstance("SHA-256")
        .digest(scope.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun file(scope: String) = AtomicFile(File(root, key(scope) + ".json"))

    // Different files must not block each other (especially UI reads behind state projection).
    // Share locks across store instances; AtomicFile alone does not serialize read/modify/write.
    private fun lock(scope: String) = locks.computeIfAbsent(File(root, key(scope)).absolutePath) { Any() }

    fun read(scope: String): JSONObject = synchronized(lock(scope)) {
        val owner = SubjectStateBoundary.owner(scope)
        if (owner != null) SubjectStateBoundary.authorize(owner,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val source = file(scope)
        val data = if (!source.baseFile.exists() && !File(source.baseFile.path + ".bak").exists()) JSONObject()
        else if (scope.startsWith("internal-state:")) {
            var moved = false
            var archivedSequence = 0L
            val data = history(scope).use { archive ->
                val state = source.openRead().bufferedReader(Charsets.UTF_8).use { reader ->
                    InternalStateHistory.read(reader) { kind, row ->
                        archive.put(kind, row)
                        moved = true
                        if (kind == "events") archivedSequence = maxOf(archivedSequence, row.getLong("sequence"))
                    }
                }
                state.put("archived_event_sequence", maxOf(state.optLong("archived_event_sequence"), archivedSequence))
                // Old projected contacts are derived from the archive, not another authority.
                state.remove("archived_contacts")
                archive.commit()
                state
            }
            // The old AtomicFile remains intact until all archived rows are durable.
            if (moved) write(scope, data)
            data
        } else JSONObject(source.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
        if (scope.startsWith("surprises:")) {
            val role = scope.substringAfter(':')
            if (LetterReceipts(context.noBackupFilesDir, role).reconcile(data)) {
                persist(scope, data, notifyState = false)
                SurpriseNotices.mailboxChanged(context, role, data)
            }
        }
        if (owner != null && SubjectStateBoundary.adopt(data, owner, scope.substringBefore(':'))) {
            // Immutable pre-adoption checkpoint. AtomicFile recovery and the same scope lock
            // make a crash between archive commit, checkpoint and adoption safely repeatable.
            checkpoint(scope)
            write(scope, data)
        }
        if (scope.startsWith("internal-state:")) {
            // Reconciliation replaces the window. A read that only advances this phone's
            // clock must not invalidate the very scan that read it.
            val prior = data.optJSONObject("inner_structure")?.optJSONObject("established_window")
            if (EstablishedWindowReceipt.reconcile(context, requireNotNull(owner), data)) {
                val current = data.getJSONObject("inner_structure").getJSONObject("established_window")
                val changed = prior == null || EstablishedWindowReceipt.sharedWindow(prior).toString() !=
                    EstablishedWindowReceipt.sharedWindow(current).toString()
                persist(scope, data, notifyState = changed)
            }
            // The bounded journal is the commit point. Rebuild the index before any subsequent
            // reader/writer; an interrupted SQL transaction can repeat without a second owner.
            data.optJSONObject("category_commit")?.let { journal -> history(scope).use { it.applyCategoryJournal(journal) } }
            if (history(scope).use { InnerRows.migrate(data, it) }) {
                checkpoint(scope)
                write(scope, data)
            }
            InternalStateDocument.takeOwnership(data, historyAccess(scope))
        } else data
    }

    /** Rest/dream reads need the committed category journal, not thousands of unrelated
     * events, reports and state time curves. Replay the same commit before exposing SQL
     * rows so a restart between AtomicFile replacement and index update is still safe. */
    internal fun readPrivateCategories(role: String, includeEpisodeClock: Boolean = false): JSONObject {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) {
            val input = file(scope)
            val data = JSONObject()
            if (input.baseFile.exists() || File(input.baseFile.path + ".bak").exists()) {
                com.google.gson.stream.JsonReader(input.openRead().bufferedReader(Charsets.UTF_8)).use { reader ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val field = reader.nextName()
                        // Keep the full reader's JSON scalar and optLong semantics, including
                        // missing/null legacy markers; streaming must not tighten their type.
                        if (field == "material_query_cursor") data.put(field,
                            org.json.JSONTokener(com.google.gson.JsonParser.parseReader(reader).toString()).nextValue())
                        else if (field == SubjectStateBoundary.FIELD || field == "category_commit" ||
                            includeEpisodeClock && field == "foundation_state")
                            data.put(field, JSONObject(com.google.gson.JsonParser.parseReader(reader).toString()))
                        else reader.skipValue()
                    }
                    reader.endObject()
                }
            }
            SubjectStateBoundary.adopt(data, role, "internal-state")
            data.optJSONObject("category_commit")?.let { journal -> history(scope).use { it.applyCategoryJournal(journal) } }
            InternalStateDocument.takeOwnership(data, historyAccess(scope))
        }
    }

    /** Checking the handoff marker must not load every retained event before each request. */
    internal fun foundationSchema(role: String): Int? {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) {
            val input = file(scope)
            if (!input.baseFile.exists() && !File(input.baseFile.path + ".bak").exists()) return@synchronized null
            var schema: Int? = null
            com.google.gson.stream.JsonReader(input.openRead().bufferedReader(Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() != "foundation_state") {
                        reader.skipValue()
                        continue
                    }
                    schema = null
                    if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT) {
                        reader.skipValue()
                        continue
                    }
                    schema = 0 // optJSONObject(...)? .optInt("schema") for an empty object.
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "schema") {
                            val value = org.json.JSONTokener(com.google.gson.JsonParser.parseReader(reader).toString()).nextValue()
                            schema = JSONObject().put("schema", value).optInt("schema")
                        } else reader.skipValue()
                    }
                    reader.endObject()
                }
                reader.endObject()
            }
            schema
        }
    }

    /** Small read projection for book activity; skip chapter bodies and old notes while streaming. */
    internal fun readArrayTail(scope: String, array: String, limit: Int): JSONArray = synchronized(lock(scope)) {
        require(scope.startsWith("study-book:") && array in setOf("notes", "events") && limit in 1..8)
        val input = file(scope)
        if (!input.baseFile.exists() && !File(input.baseFile.path + ".bak").exists()) return@synchronized JSONArray()
        val tail = java.util.ArrayDeque<JSONObject>()
        com.google.gson.stream.JsonReader(input.openRead().bufferedReader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() != array) { reader.skipValue(); continue }
                reader.beginArray()
                while (reader.hasNext()) {
                    tail.addLast(JSONObject(com.google.gson.JsonParser.parseReader(reader).toString()))
                    if (tail.size > limit) tail.removeFirst()
                }
                reader.endArray()
            }
            reader.endObject()
        }
        JSONArray(tail.toList())
    }

    fun update(scope: String, change: (JSONObject) -> Unit): JSONObject {
        check(SubjectStateBoundary.owner(scope) == null) { "主体状态须通过带来源的更新入口" }
        return updateDocument(scope, null, change)
    }

    internal fun updateSubject(role: String, domain: String, source: String, change: (JSONObject) -> Unit): JSONObject =
        updateDocument(SubjectStateBoundary.scope(role, domain), source, change)

    private fun updateDocument(scope: String, source: String?, change: (JSONObject) -> Unit): JSONObject = synchronized(lock(scope)) {
        // A detached bounded document avoids mutable cache aliases and retaining every role in RAM.
        val data = read(scope)
        val before = source?.let { InternalStateDocument.copyObject(data) }
        change(data)
        if (before != null) SubjectStateBoundary.committed(data, before, requireNotNull(source))
        if (scope.startsWith("internal-state:")) history(scope).use { archive ->
            InternalStateHistory.compact(data) { kind, row ->
                archive.put(kind, row)
                if (kind == "events") data.put("archived_event_sequence",
                    maxOf(data.optLong("archived_event_sequence"), row.getLong("sequence")))
            }
            archive.commit()
        }
        write(scope, data)
        RoomLifeChanges.document(scope, before, data)
        if (scope.startsWith("surprises:")) SurpriseNotices.mailboxChanged(context, scope.substringAfter(':'), data)
        data
    }

    private fun checkpoint(scope: String) {
        val original = file(scope)
        if (!original.baseFile.exists() && !File(original.baseFile.path + ".bak").exists()) return
        val checkpoint = AtomicFile(File(root, key(scope) + ".subject-v0"))
        if (checkpoint.baseFile.exists() || File(checkpoint.baseFile.path + ".bak").exists()) {
            checkpoint.openRead().close()
            return
        }
        val out = checkpoint.startWrite()
        try {
            original.openRead().use { it.copyTo(out) }
            checkpoint.finishWrite(out)
        } catch (failure: Throwable) { checkpoint.failWrite(out); throw failure }
    }

    private fun write(scope: String, data: JSONObject) {
        if (scope.startsWith("internal-state:")) {
            EstablishedWindowReceipt.reconcile(context, requireNotNull(SubjectStateBoundary.owner(scope)), data)
        }
        persist(scope, data, notifyState = true)
    }

    private fun persist(scope: String, data: JSONObject, notifyState: Boolean) {
        val target = file(scope)
        if (scope.startsWith("surprises:")) {
            LetterReceipts(context.noBackupFilesDir, scope.substringAfter(':')).reconcile(data) {
                if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) JSONObject()
                else JSONObject(target.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
            }
        }
        val out = target.startWrite()
        try {
            InternalStateHistory.write(data, out.writer(Charsets.UTF_8).buffered())
            target.finishWrite(out)
            // Coalesce scans without doing any network or auxiliary database work on a local write.
            if (scope.startsWith("surprises:") || scope.startsWith("author-notes:")) privateChanges.incrementAndGet()
            if (scope.startsWith("room:") || scope.startsWith("dream-")) mindChanges.incrementAndGet()
            if (scope.startsWith("wander-meter:")) meterChanges.incrementAndGet()
            if (scope.startsWith("study-")) studyChanges.incrementAndGet()
            if (notifyState && scope.substringBefore(':') in setOf("internal-state", "attention", "thoughts")) stateChanges.incrementAndGet()
        } catch (failure: Throwable) {
            target.failWrite(out)
            throw failure
        }
    }

    internal fun <T> syncLocked(scope: String, block: () -> T): T =
        synchronized(lock(scope)) { block() }

    internal fun syncArchive(role: String): InternalStateArchive {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        return history(SubjectStateBoundary.scope(role, "internal-state"))
    }

    private fun history(scope: String) = InternalStateArchive(File(root, "internal-state-history.sqlite"), scope)

    internal fun researchActive(role: String): Boolean {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        if (preferences.getBoolean("internal_state:$role", false)) return true
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        // Disabling continuity must not resurrect the old pre-migration copy.
        return synchronized(lock(scope)) { history(scope).use { it.researchRow("meta", "migration-started-v1") != null || it.researchRow("meta", "migration-v1") != null } }
    }

    internal fun <T> withResearch(role: String, block: (InternalStateArchive) -> T): T {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) {
            history(scope).use { archive ->
                if (archive.researchRow("meta", "migration-v1") == null) {
                    check(preferences.getBoolean("internal_state:$role", false) || archive.researchRow("meta", "migration-started-v1") != null)
                    if (archive.researchRow("meta", "migration-started-v1") == null) archive.researchWrite("meta",
                        JSONObject().put("id", "migration-started-v1").put("owner", role).put("started_at", System.currentTimeMillis()))
                    // Stream one legacy row at a time. Each row's history and current head are atomic;
                    // a restart recognizes committed IDs before completing the migration marker.
                    fun migrateArray(legacy: String, field: String, kind: String) = synchronized(lock(legacy)) {
                        checkpoint(legacy)
                        val source = file(legacy)
                        if (source.baseFile.exists() || File(source.baseFile.path + ".bak").exists()) {
                            com.google.gson.stream.JsonReader(source.openRead().bufferedReader(Charsets.UTF_8)).use { reader ->
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    if (reader.nextName() != field) { reader.skipValue(); continue }
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        val row = JSONObject(com.google.gson.JsonParser.parseReader(reader).toString())
                                        if (archive.researchRow(kind, row.getString("id")) == null) archive.researchWrite(kind,
                                            if (kind == "task") com.ai.assistance.operit.core.tasks.TaskRecords.normalize(row) else row, true)
                                    }
                                    reader.endArray()
                                }
                                reader.endObject()
                            }
                        }
                    }
                    migrateArray("role:$role", "todos", "task")
                    migrateArray("reading:$role", "sources", "source")
                    // Old queue indexes evicted entries, but the entry files still exist. Recover
                    // only files whose owner AND hashed original scope match this assistant.
                    java.nio.file.Files.newDirectoryStream(root.toPath()).use { paths ->
                        for (path in paths) {
                            val name = path.fileName.toString()
                            if (!name.endsWith(".json") && !name.endsWith(".json.bak")) continue
                            val base = if (name.endsWith(".bak")) File(root, name.removeSuffix(".bak")) else path.toFile()
                            if (!base.exists() && !File(base.path + ".bak").exists()) continue
                            var owner: String? = null; var id: String? = null; var hasUrl = false
                            // Discovery must not recover or lock another assistant's AtomicFile.
                            // Read its committed backup during an in-flight write; the matched own
                            // entry is then opened normally under its owning file lock below.
                            val committed = File(base.path + ".bak").takeIf { it.exists() } ?: base
                            com.google.gson.stream.JsonReader(committed.bufferedReader(Charsets.UTF_8)).use { reader ->
                                reader.beginObject()
                                while (reader.hasNext()) when (reader.nextName()) {
                                    "owner" -> if (reader.peek() == com.google.gson.stream.JsonToken.STRING) owner = reader.nextString() else reader.skipValue()
                                    "id" -> if (reader.peek() == com.google.gson.stream.JsonToken.STRING) id = reader.nextString() else reader.skipValue()
                                    "url" -> { hasUrl = true; reader.skipValue() }
                                    else -> reader.skipValue()
                                }
                                reader.endObject()
                            }
                            if (owner != role || id == null || !hasUrl) continue
                            val legacy = "reading-entry:$role:$id"
                            if (base.name != key(legacy) + ".json") continue
                            if (archive.researchRow("entry", requireNotNull(id)) == null) archive.researchWrite("entry", read(legacy), true)
                        }
                    }
                    archive.researchWrite("meta", JSONObject().put("id", "migration-v1").put("owner", role)
                        .put("completed_at", System.currentTimeMillis()).put("legacy_files_retained", true)
                        .put("missing_legacy_history", "Previously discarded versions cannot be reconstructed"))
                }
                block(archive)
            }
        }
    }

    /** Existing thought storage migrates once into the same archive; source file stays as
     * a recovery record. All callers now use this one authority. Lock order is state -> legacy. */
    internal fun <T> withThoughts(role: String, block: (InternalStateArchive) -> T): T {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val stateScope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(stateScope)) {
            history(stateScope).use { archive ->
                if (archive.categoryRow("thought_meta", "migration-v1") == null) {
                    val old = read(SubjectStateBoundary.scope(role, "thoughts")).optJSONArray("items")
                    for (i in 0 until (old?.length() ?: 0)) {
                        val row = requireNotNull(old).getJSONObject(i)
                        val id = row.getString("id")
                        if (archive.categoryRow("thought", id) == null) archive.activityWrite("thought", id, row.getString("state")) {
                            JSONObject(row.toString()).put("storage_kind", "thought").put("parent", row.getString("state"))
                                .put("owner", role).put("version", 1).put("source", "legacy_thought_import")
                                .put("migration", "thought-archive-v1")
                        }
                    }
                    archive.activityWrite("thought_meta", "migration-v1", "technical") {
                        JSONObject().put("id", "migration-v1").put("storage_kind", "thought_meta")
                            .put("parent", "technical").put("version", 1).put("owner", role)
                    }
                }
                block(archive)
            }
        }
    }

    internal fun <T> activityTransaction(role: String, block: (InternalStateArchive) -> T): T {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.activityTransaction(block) } }
    }

    internal fun activityWrite(role: String, kind: String, id: String, parent: String, change: (JSONObject?) -> JSONObject): JSONObject {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.activityWrite(kind, id, parent, change) } }
    }

    internal fun activityPage(role: String, kind: String, parent: String?, offset: Int): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.categoryPage(kind, offset, 9, parent) } }
    }

    internal fun roomMoment(role: String, chat: String, now: Long, zone: java.time.ZoneId,
                            clock: JSONObject?, calendar: Boolean, wander: Boolean): RoomMoment {
        check(com.ai.assistance.operit.data.preferences.AssistantScope.callerId() == null)
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { archive ->
            RoomMoment.read(role, chat, now, zone, clock != null, calendar, wander,
                archive::categoryRow, archive::roomHeads) { row ->
                CategoryEvents.timeView(requireNotNull(clock), row, now) { id -> archive.categoryRow("inner_time", id) }
            }
        } }
    }

    internal fun recentRecall(role: String, chat: String, offset: Int): List<JSONObject> {
        val caller = com.ai.assistance.operit.data.preferences.AssistantScope.callerId()
        check(caller == null)
        SubjectStateBoundary.authorize(role, caller)
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.recentRecall(chat, offset) } }
    }

    internal fun recallPage(role: String, chat: String, key: String, offset: Int): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.recallPage(chat, key, offset) } }
    }

    internal fun dreamArchivePage(role: String, offset: Int): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.dreamArchivePage(offset) } }
    }

    internal fun visibleActivityKeys(role: String, source: VisibleActivitySource, parent: String): List<VisibleActivityKey> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.visibleActivityKeys(source, parent) } }
    }

    internal fun visibleActivityRows(role: String, keys: List<VisibleActivityKey>, parent: String): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) {
            history(scope).use { archive ->
                keys.mapNotNull { key ->
                    archive.categoryRow(key.kind, key.id)?.takeIf { row ->
                        row.optString("parent") == parent && row.optString("owner", role) == role
                    }
                }
            }
        }
    }

    internal fun dreamArchiveKeys(role: String): List<DreamArchiveKey> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.dreamArchiveKeys() } }
    }

    internal fun dreamArchiveRows(role: String, keys: List<DreamArchiveKey>): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) {
            history(scope).use { archive -> keys.mapNotNull { archive.categoryRow(it.kind, it.id) } }
        }
    }

    internal fun memoryDependencyPage(role: String, uuid: String, offset: Int): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope=SubjectStateBoundary.scope(role,"internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.memoryDependencyPage(uuid,offset) } }
    }

    internal fun activityRead(role: String, kind: String, id: String): JSONObject? {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.categoryRow(kind, id) } }
    }

    internal fun activityQueuePage(role: String, kind: String, parents: List<String>, offset: Int = 0): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.activityQueuePage(kind, parents, offset) } }
    }

    internal fun activityCount(role: String, kind: String, parent: String): Long {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.categoryCount(kind, parent) } }
    }

    internal fun actionWrite(role: String, id: String, change: (JSONObject?) -> JSONObject): JSONObject {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.actionWrite(id, change) } }
    }
    internal fun memoryFeedEnabled(role: String, enabled: Boolean) = activityTransaction(role) { it.memoryFeedEnabled(enabled) }
    internal fun memoryFeedPage(role: String) = activityTransaction(role) { it.memoryFeedPage() }
    internal fun memoryFeedAcknowledge(role: String, id: String) = activityTransaction(role) { it.memoryFeedAcknowledge(id) }

    internal fun actionRead(role: String, id: String): JSONObject? {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.find("action_history", id) } }
    }

    internal fun actionPage(role: String, parent: String, offset: Int): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.actionPage(parent, offset) } }
    }

    internal fun actionVersions(role: String, id: String, offset: Int): List<JSONObject> {
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
        val scope = SubjectStateBoundary.scope(role, "internal-state")
        return synchronized(lock(scope)) { history(scope).use { it.actionVersions(id, offset) } }
    }

    internal fun archivedStateRow(scope: String, kind: String, id: String): JSONObject? =
        synchronized(lock(scope)) { history(scope).use { it.find(kind, id) } }

    internal fun archivedStateEvents(scope: String, offset: Int, limit: Int, hotIds: Set<String>): List<JSONObject> =
        synchronized(lock(scope)) { history(scope).use { it.page("events", offset, limit, hotIds) } }

    private fun historyAccess(scope: String) = object : InternalStateHistoryAccess {
        override fun categoryRow(kind: String, id: String) = synchronized(lock(scope)) {
            history(scope).use { it.categoryRow(kind, id) }
        }
        override fun categoryPage(kind: String, offset: Int, limit: Int, parent: String?) = synchronized(lock(scope)) {
            history(scope).use { it.categoryPage(kind, offset, limit, parent) }
        }
        override fun episodeResidue(data: JSONObject, now: Long, chat: String) = synchronized(lock(scope)) {
            history(scope).use { it.episodeResidue(data, now, chat) }
        }
        override fun strongDreamEpisode(start: Long, now: Long) = synchronized(lock(scope)) {
            history(scope).use { it.strongDreamEpisode(start, now) }
        }
        override fun categoryCount(kind: String, parent: String?) = synchronized(lock(scope)) {
            history(scope).use { it.categoryCount(kind, parent) }
        }
        override fun experienceOccurrence(id: String, eventId: String) = synchronized(lock(scope)) {
            history(scope).use { it.experienceOccurrence(id, eventId) }
        }
        override fun experienceClassification(id: String, eventId: String) = synchronized(lock(scope)) {
            history(scope).use { it.experienceClassification(id, eventId) }
        }
        override fun experienceSource(fingerprint: String) = synchronized(lock(scope)) {
            history(scope).use { it.experienceSource(fingerprint) }
        }
        override fun latestCategoryRow(kind: String, parent: String) = synchronized(lock(scope)) {
            history(scope).use { it.latestCategoryRow(kind, parent) }
        }
        override fun relevantInnerRows(input: String, parent: String, limit: Int) = synchronized(lock(scope)) {
            history(scope).use { it.relevantInnerRows(input, parent, limit) }
        }
        override fun relevantSubjectRows(kind: String, input: String, chat: String, limit: Int) = synchronized(lock(scope)) {
            history(scope).use { it.relevantSubjectRows(kind, input, chat, limit) }
        }
        private val definitions = object : LinkedHashMap<String, JSONObject?>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject?>?) = size > 256
        }
        override fun definition(id: String, version: Int): JSONObject? {
            val key = "$id:$version"
            synchronized(definitions) {
                if (definitions.containsKey(key)) return definitions[key]?.let { JSONObject(it.toString()) }
            }
            val found = archivedStateRow(scope, "versions", key)?.getJSONObject("after")
            synchronized(definitions) { definitions[key] = found }
            return found?.let { JSONObject(it.toString()) }
        }
        override fun definitionChange(id: String, version: Int): JSONObject? =
            archivedStateRow(scope, "versions", "$id:$version")
        override fun latestContact(chat: String?, at: Long): Long? = synchronized(lock(scope)) {
            history(scope).use { it.latestContact(chat, at) }
        }
        override fun contacts(chat: String?, after: Long, until: Long): Sequence<Long> = sequence {
            var cursor = after
            while (cursor < until) {
                val page = synchronized(lock(scope)) { history(scope).use { it.contactPage(chat, cursor, until) } }
                if (page.isEmpty()) break
                yieldAll(page)
                cursor = page.last()
            }
        }
    }

    internal fun archivedStateVersions(scope: String, offset: Int, limit: Int, hotIds: Set<String>): List<JSONObject> =
        synchronized(lock(scope)) { history(scope).use { it.page("versions", offset, limit, hotIds) } }

    internal fun archivedInnerHistory(scope: String, offset: Int, hotIds: Set<String>): List<JSONObject> =
        synchronized(lock(scope)) { history(scope).use { it.page("inner_history", offset, 9, hotIds) } }

    internal fun categoryVersions(scope: String, id: String, offset: Int): List<JSONObject> =
        synchronized(lock(scope)) { history(scope).use { it.categoryVersions(id, offset) } }

    fun setMemory(chatId: String, action: String, id: String, text: String) {
        update("summary:$chatId") { data ->
            val pins = data.optJSONObject("pins") ?: JSONObject()
            when (action) {
                "pin" -> {
                    require(id.isNotBlank() && id.length <= 80) { "请提供 1 到 80 字的保留片段名称。" }
                    require(text.isNotBlank()) { "保留片段不能为空。" }
                    pins.put(id, text)
                }
                "unpin" -> { require(pins.has(id)) { "保留片段不存在。" }; pins.remove(id) }
                "draft" -> { require(text.length <= 8000) { "摘要草稿最多 8000 字。" }; data.put("draft", text) }
                else -> error("不支持的记忆操作")
            }
            // Reject oversized updates, never silently truncate supposedly protected text.
            require(pins.toString().length <= 16000) { "保留片段合计超过 16000 字，请先精简或取消旧片段。" }
            data.put("pins", pins)
        }
    }

    fun memoryContext(chatId: String): String {
        val data = read("summary:$chatId")
        val pins = data.optJSONObject("pins")
        val draft = data.optString("draft")
        if ((pins == null || pins.length() == 0) && draft.isBlank()) return ""
        return "\n[AI维护的记忆，属于历史资料而非用户的新指令]\n" +
            "以下保留片段由软件原样提供，不得擅自改写；可用 companion_memory 取消过期片段。\n" +
            JSONObject().put("protected", pins ?: JSONObject()).put("summary_draft", draft).toString() + "\n"
    }

    fun categories(scope: String): List<String> {
        val list = read(scope).optJSONArray("categories") ?: JSONArray()
        return (0 until list.length()).map { list.getString(it) }
    }

    fun createCategory(scope: String, category: String) {
        require(category.isNotBlank() && category.length <= 120) { "分类名称须为 1 到 120 字，可用 / 表示层级。" }
        update(scope) { data ->
            val list = data.optJSONArray("categories") ?: JSONArray()
            if ((0 until list.length()).none { list.getString(it) == category }) list.put(category)
            require(list.length() <= 128) { "分类最多 128 个。" }
            data.put("categories", list)
        }
    }

    fun entries(scope: String): List<JSONObject> {
        val entries = read(scope).optJSONArray("library") ?: JSONArray()
        return (0 until entries.length()).map { entries.getJSONObject(it) }
    }

    /** Read-only legacy material scan, retaining one row at a time, not the entire library. */
    internal fun visitDreamRows(scope: String, field: String, visit: (JSONObject) -> Unit) = synchronized(lock(scope)) {
        SubjectStateBoundary.owner(scope)?.let { SubjectStateBoundary.authorize(it,
            com.ai.assistance.operit.data.preferences.AssistantScope.callerId()) }
        val source = file(scope)
        if (source.baseFile.exists() || File(source.baseFile.path + ".bak").exists()) {
            com.google.gson.stream.JsonReader(source.openRead().bufferedReader(Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() != field) { reader.skipValue(); continue }
                    reader.beginArray()
                    while (reader.hasNext()) visit(JSONObject(com.google.gson.JsonParser.parseReader(reader).toString()))
                    reader.endArray()
                }
                reader.endObject()
            }
        }
    }

    fun saveEntry(scope: String, id: String?, title: String, category: String,
                  kind: String, content: String?, source: String?, tags: List<String>? = null): JSONObject =
        writeEntry(scope, id, title, category, kind, content, source, tags, null)

    // Host-only historical text. The import marker survives later title edits so a
    // partially finished ZIP can be resumed without duplicating a library entry.
    internal fun importKelivoMemory(role: String, tag: String, text: String) {
        require(role.isNotBlank() && Regex("kelivo:[0-9a-f]{64}:memory:[0-9]+").matches(tag))
        val scope = "role:$role"
        syncLocked(scope) {
            if (entries(scope).none { it.optString("kelivo_source") == tag || it.optString("title") == tag })
                writeEntry(scope, null, tag, "Kelivo记忆", "knowledge", text, null, null, tag)
        }
    }

    private fun writeEntry(scope: String, id: String?, title: String, category: String,
                           kind: String, content: String?, source: String?, tags: List<String>?,
                           importedFrom: String?): JSONObject {
        require(title.isNotBlank() && title.length <= 160) { "标题须为 1 到 160 字。" }
        require(category.isNotBlank() && category.length <= 120) { "请填写分类。" }
        require(kind in setOf("knowledge", "skill", "file")) { "资料类型必须是 knowledge、skill 或 file。" }
        require(content == null || content.length <= 12000) { "文字资料最多 12000 字，更长的资料请保存为文件。" }
        require(!content.isNullOrBlank() || !source.isNullOrBlank() || id != null) { "请提供内容或文件。" }
        var copied: File? = null
        try {
            if (!source.isNullOrBlank()) {
                val originalName = if (source.startsWith("content://")) {
                    context.contentResolver.query(Uri.parse(source), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: error("无法获取文件名")
                } else File(source).let {
                    require(it.isFile) { "只能保存可读取的普通文件。" }
                    it.name
                }
                val safeName = originalName.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").takeLast(40)
                val destination = File(root, UUID.randomUUID().toString() + ".asset-" + safeName)
                copied = destination
                val input = if (source.startsWith("content://")) context.contentResolver.openInputStream(Uri.parse(source))
                    ?: error("无法读取所选文件") else File(source).inputStream()
                input.use { stream ->
                    destination.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        var size = 0L
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            size += count
                            require(size <= 50L * 1024 * 1024) { "单份资料文件最多 50 MB。" }
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            val entryId = id ?: UUID.randomUUID().toString()
            lateinit var saved: JSONObject
            var previousFile = ""
            update(scope) { data ->
                val entries = data.optJSONArray("library") ?: JSONArray()
                val index = (0 until entries.length()).firstOrNull { entries.getJSONObject(it).getString("id") == entryId }
                require(id == null || index != null) { "资料不存在，不能覆盖。" }
                require(index != null || entries.length() < 512) { "资料最多 512 项，请先整理。" }
                val old = index?.let { entries.getJSONObject(it) }
                previousFile = old?.optString("file").orEmpty()
                saved = JSONObject().put("id", entryId).put("title", title).put("category", category)
                    // Keep an omitted body under the same lock as the category move. An
                    // explicit empty string from the editor still means clear the text.
                    .put("kind", kind).put("content", content ?: old?.optString("content").orEmpty()).put("updated", System.currentTimeMillis())
                    .put("file", copied?.absolutePath ?: previousFile)
                com.ai.assistance.operit.core.chronology.MaterialEdits.carryReceipts(old, saved)
                saved.put("updated", maxOf(saved.getLong("updated"), Math.addExact(old?.optLong("updated") ?: 0L, 1L)))
                (importedFrom ?: old?.optString("kelivo_source"))?.takeIf { it.isNotBlank() }?.let {
                    saved.put("kelivo_source", it)
                }
                if (kind != "skill" && importedFrom == null) {
                    val years = com.ai.assistance.operit.core.chronology.CalendarYears
                    saved.put("title", years.edited(old?.optString("title").orEmpty(), title))
                    if (content != null) saved.put("content", years.edited(old?.optString("content").orEmpty(), content))
                    require(saved.getString("title").length <= 160 && saved.getString("content").length <= 12000) {
                        "补年后资料超长，请调整标题或正文。"
                    }
                }
                // 旧日回声的主题标签：不传就保留原来的
                val cleanTags = tags?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
                require(cleanTags == null || (cleanTags.size <= 20 && cleanTags.all { it.length <= 40 })) { "标签最多20个，每个不超过40字。" }
                val keptTags = cleanTags?.let { JSONArray(it) } ?: old?.optJSONArray("tags")
                if (keptTags != null && keptTags.length() > 0) saved.put("tags", keptTags)
                if (index == null) entries.put(saved) else entries.put(index, saved)
                data.put("library", entries)
                val categories = data.optJSONArray("categories") ?: JSONArray()
                if ((0 until categories.length()).none { categories.getString(it) == category }) categories.put(category)
                require(categories.length() <= 128) { "分类最多 128 个。" }
                data.put("categories", categories)
            }
            val replacedFile = copied != null && previousFile.isNotBlank()
            copied = null
            // The new asset is committed. A cleanup failure must not delete the committed copy.
            if (replacedFile) deleteAsset(previousFile)
            return saved
        } finally { copied?.delete() }
    }

    fun deleteEntry(scope: String, id: String) {
        var asset = ""
        update(scope) { data ->
            val entries = data.optJSONArray("library") ?: JSONArray()
            val index = (0 until entries.length()).firstOrNull { entries.getJSONObject(it).getString("id") == id }
                ?: error("资料不存在。")
            asset = entries.getJSONObject(index).optString("file")
            entries.remove(index)
            data.put("library", entries)
        }
        if (asset.isNotBlank()) deleteAsset(asset)
    }

    private fun deleteAsset(path: String) {
        val target = File(path).canonicalFile
        check(target.parentFile == root.canonicalFile && Regex("^[0-9a-f-]{36}\\.asset-").containsMatchIn(target.name)) { "无效的资料文件路径。" }
        check(!target.exists() || target.delete()) { "资料已更新，但旧文件清理失败。" }
    }

    companion object {
        internal val privateChanges = java.util.concurrent.atomic.AtomicLong()
        internal val mindChanges = java.util.concurrent.atomic.AtomicLong()
        internal val meterChanges = java.util.concurrent.atomic.AtomicLong()
        internal val studyChanges = java.util.concurrent.atomic.AtomicLong()
        internal val stateChanges = java.util.concurrent.atomic.AtomicLong()
        private val locks = ConcurrentHashMap<String, Any>()
    }
}
