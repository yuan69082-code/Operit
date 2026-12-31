package com.ai.assistance.operit.core.chronology

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Pass Context.noBackupFilesDir. Use on an IO thread, one journal per owner and space. */
internal class YearRevisionJournal(
    noBackupFilesDir: File,
    private val roleId: String,
    private val spaceId: String
) {
    data class Snapshot(val version: String, val text: String) {
        init { require(version.isNotBlank()) }
        override fun toString() = "Snapshot(…)"
    }

    data class Revision(
        val operationId: String, val roleId: String, val spaceId: String,
        val recordId: String, val field: String, val before: Snapshot,
        val after: String, val evidence: String
    ) {
        init {
            require(listOf(operationId, roleId, spaceId, recordId, field, evidence).all { it.isNotBlank() })
            require(after.isNotBlank() && before.text != after)
        }
        override fun toString() = "Revision(…)"
    }

    enum class State { PREPARED, CANCELLED, APPLYING, APPLIED, CONFLICT, RESTORING, RESTORED, RESTORE_CONFLICT }

    data class Entry(
        val revision: Revision, val state: State,
        val appliedVersion: String? = null, val restoredVersion: String? = null,
        val preparedAt: Long = System.currentTimeMillis()
    ) {
        override fun toString() = "Entry($state)"
    }

    fun interface Target {
        /**
         * Atomically check ownership, record, field, version AND exact text. Commit the edit
         * and mutationId receipt together. Replay returns that original version even after
         * later edits. Null means definitive conflict. Throw on uncertain outcomes so the
         * same mutation can be resumed after restart.
         */
        suspend fun compareAndSet(revision: Revision, expected: Snapshot, replacement: String, mutationId: String): String?
    }

    private companion object {
        val monitor = Any()
        fun hash(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private val owner = hash(roleId.length.toString() + ":" + roleId + spaceId)
    private val directory = File(noBackupFilesDir, "year-revisions/$owner")

    init {
        require(roleId.isNotBlank() && spaceId.isNotBlank() && noBackupFilesDir.isAbsolute)
    }

    // Never hold a file lock across a repository call.
    private fun <T> locked(block: () -> T): T = synchronized(monitor) {
        check(directory.mkdirs() || directory.isDirectory)
        RandomAccessFile(File(directory, "journal.lock"), "rw").use { file ->
            val lock = file.channel.lock()
            try { block() } finally { lock.release() }
        }
    }

    private fun path(id: String) = File(directory, hash(id) + ".json")

    private fun save(entry: Entry): Entry {
        val r = entry.revision
        val json = JSONObject().put("schema", 1).put("role", roleId).put("space", spaceId)
            .put("operation", r.operationId).put("record", r.recordId).put("field", r.field)
            .put("beforeVersion", r.before.version).put("before", r.before.text).put("after", r.after)
            .put("evidence", r.evidence).put("preparedAt", entry.preparedAt).put("state", entry.state.name)
            .put("applied", entry.appliedVersion).put("restored", entry.restoredVersion).toString()
        val bytes = json.toByteArray()
        require(bytes.toString(Charsets.UTF_8) == json) { "原文含无效字符，修订已停止" }
        val pending = File(directory, "pending.tmp")
        FileOutputStream(pending).use { it.write(bytes); it.fd.sync() }
        Files.move(pending.toPath(), path(r.operationId).toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return entry
    }

    private fun load(file: File): Entry {
        val raw = file.readText()
        try {
            val j = JSONObject(raw)
            check(j.getInt("schema") == 1 && j.getString("role") == roleId && j.getString("space") == spaceId)
            val id = j.getString("operation")
            check(file == path(id))
            val r = Revision(id, roleId, spaceId, j.getString("record"), j.getString("field"),
                Snapshot(j.getString("beforeVersion"), j.getString("before")), j.getString("after"), j.getString("evidence"))
            return Entry(r, State.valueOf(j.getString("state")),
                if (j.has("applied")) j.getString("applied") else null,
                if (j.has("restored")) j.getString("restored") else null, j.getLong("preparedAt"))
        } catch (_: Exception) {
            // Android's JSON exceptions may include the entire document.
            error("修订记录损坏或归属不符，已停止处理")
        }
    }

    // Keep only a small index in the settings screen, even after a large repair.
    fun <T> mapEntries(read: (Entry) -> T): List<T> {
        val files = locked { checkNotNull(directory.listFiles()).filter { it.extension == "json" } }
        return files.map { read(load(it)) } // saves atomically replace whole files
    }

    fun operationIds(): List<String> = mapEntries { it.revision.operationId }

    fun read(id: String): Entry? = locked { path(id).takeIf { it.isFile }?.let(::load) }

    fun prepare(revision: Revision): Entry = locked {
        require(revision.roleId == roleId && revision.spaceId == spaceId) { "角色或记忆空间不符" }
        val file = path(revision.operationId)
        if (file.exists()) load(file).also { require(it.revision == revision) { "操作号已绑定其他修订" } }
        else save(Entry(revision, State.PREPARED))
    }

    private fun transition(id: String, from: State, to: State, version: String? = null): Entry = locked {
        val old = load(path(id))
        if (old.state != from) old else save(old.copy(state = to,
            appliedVersion = if (to == State.APPLIED) version else old.appliedVersion,
            restoredVersion = if (to == State.RESTORED) version else old.restoredVersion))
    }

    // Never label an in-flight write as cancelled. Resolve its receipt before offering undo.
    fun cancel(id: String) = transition(id, State.PREPARED, State.CANCELLED)
    suspend fun apply(id: String, target: Target) = execute(id, target, false)
    suspend fun restore(id: String, target: Target) = execute(id, target, true)

    private suspend fun execute(id: String, target: Target, undo: Boolean): Entry {
        val writing = if (undo) State.RESTORING else State.APPLYING
        val entry = transition(id, if (undo) State.APPLIED else State.PREPARED, writing)
        if (entry.state != writing) return entry
        val r = entry.revision
        val expected = if (undo) Snapshot(checkNotNull(entry.appliedVersion), r.after) else r.before
        val version = target.compareAndSet(r, expected, if (undo) r.before.text else r.after,
            "year:" + hash("$owner:$writing:$id"))
        val result = when {
            version == null -> if (undo) State.RESTORE_CONFLICT else State.CONFLICT
            else -> {
                check(version.isNotBlank() && version != expected.version) { "修订未取得新版本" }
                if (undo) State.RESTORED else State.APPLIED
            }
        }
        return transition(id, writing, result, version)
    }
}
