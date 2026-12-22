package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.SubjectStateBoundary
import com.ai.assistance.operit.util.BugNotebook
import org.json.JSONObject

/** Write only passive copies. Device A can never publish an update to a job created on B. */
internal class WorkReplica(context: Context, private val role: String, private val first: Boolean) : CompanionSource {
    override val domain = "work"
    private val store = CompanionStore(context)
    private val archive = store.syncArchive(role)
    private val state = SubjectStateBoundary.scope(role, "internal-state")
    private val meter = "wander-meter:$role"
    private val mine = if (first) "a" else "b"
    private val peer = if (first) "b" else "a"
    private val kinds = mapOf("runtime_run" to "peer_run", "life_activity" to "peer_checkpoint")
    private var since = -1L
    override fun generation() = archive.syncRevision() + CompanionStore.meterChanges.get()
    override fun rescan() { since = -1L }

    override fun keys(): List<String> {
        val now = archive.syncRevision()
        val changes = archive.syncKeys(kinds.keys, since).map { "$mine:$it" }
        since = now
        return if (first) changes + "meter" else changes
    }

    private fun parts(key: String): List<String> = key.split(':', limit = 3).also {
        require(it.size == 3 && it[0] in setOf(mine, peer) && it[1] in kinds && it[2].isNotBlank())
    }

    private fun projection(kind: String, row: JSONObject): JSONObject {
        val out = JSONObject()
        val fields = when (kind) {
            "runtime_run" -> listOf("chain","attempt","activity","source","status","detail","updated_at",
                "tools_touched","response_completed","steps","error_type","error","stack")
            else -> listOf("progress","progress_note","progress_at","next_step","obstacle","motivation",
                "choice","choice_at","choice_note","phase","tools_used","resume_count","interrupted_at","last_interruption")
        }
        for (field in listOf("id","at","owner","version","source_chat") + fields) if (row.has(field)) {
            val value = row.get(field)
            out.put(field, if (field == "error" || field == "stack") BugNotebook.redact(value.toString(), 24000) else value)
        }
        return out
    }

    override fun read(key: String): JSONObject? {
        if (key == "meter") return store.read(meter).takeIf { it.length() > 0 }
        val (side, kind, id) = parts(key)
        return archive.categoryRow(if (side == mine) kind else kinds.getValue(kind), id)?.let { projection(kind, it) }
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        requireNotNull(row)
        if (key == "meter") {
            require(!first)
            store.syncLocked(meter) {
                check(read(key)?.toString() == expected) { "companion_changed_locally" }
                store.update(meter) { target ->
                    target.keys().asSequence().toList().forEach { target.remove(it) }
                    row.keys().forEach { target.put(it, row.getJSONObject(it)) }
                }
            }
            return
        }
        val (side, kind, id) = parts(key)
        require(side == peer && row.getString("id") == id && row.getString("owner") == role)
        val target = kinds.getValue(kind)
        val copy = projection(kind, row).put("parent", "private").put("other_phone", true)
        if (kind == "runtime_run") copy.getString("activity")
        store.syncLocked(state) {
            val prior = archive.categoryRow(target, id)
            check(prior?.let { projection(kind, it).toString() } == expected) { "companion_changed_locally" }
            archive.receiveCurrent(target, id, prior?.toString(), copy)
        }
    }

    override fun close() = archive.close()
}
