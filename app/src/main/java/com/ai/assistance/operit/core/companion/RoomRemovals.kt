package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * The existing study sync carries only removal proofs. All source text stays
 * inside its original room. Lock order matches research migration: state, then
 * legacy document. Persist the intent before touching a head or index.
 */
internal class RoomRemovals(context: Context, private val role: String) {
    private val store = CompanionStore(context)
    private val state = SubjectStateBoundary.scope(role, "internal-state")
    private val ledger = "study-room-removals:$role"
    private val reading = "reading:$role"

    fun <T> locked(block: () -> T): T {
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        return store.syncLocked(state) {
            val data = store.read(ledger)
            if (data.has("pending")) finish(data.getJSONArray("pending"))
            block()
        }
    }

    fun export(): JSONArray {
        check(AssistantScope.callerId() == null)
        return locked {
            val rows = store.read(ledger).optJSONArray("rows").objects()
            JSONArray(rows.sortedBy(RoomRecordPolicy::key))
        }
    }

    fun receive(rows: JSONArray) {
        check(AssistantScope.callerId() == null)
        locked { enqueue(rows.objects()) }
    }

    private fun enqueue(rows: List<JSONObject>) {
        val previous = store.read(ledger).optJSONArray("rows").objects().associateBy(RoomRecordPolicy::key)
        val incoming = rows.associateBy(RoomRecordPolicy::key)
        // All observations stay in the ledger. Only the exact head at this
        // device becomes pending, including a repeated proof after old import.
        val work = incoming.values.groupBy { it.getString("kind") to it.getString("id") }.mapNotNull { (key, proofs) ->
            val current = head(RoomRecordPolicy.kind(key.first), key.second) ?: return@mapNotNull null
            proofs.firstOrNull { RoomRecordPolicy.applies(it, current, role) }
        }.sortedBy { it.getString("kind") != "entry" }
        // A whole-entry proof already covers that head and its annotations.
        // Apply it first, before erasing a note can change the article proof.
        if (work.isEmpty() && incoming.keys.all { it in previous }) return
        val pending = JSONArray(work)
        store.update(ledger) {
            it.put("rows", JSONArray((previous + incoming).toSortedMap().values.toList()))
            if (work.isNotEmpty()) it.put("pending", pending)
        }
        if (work.isNotEmpty()) finish(pending)
    }

    // A legacy article tombstone has no URL and is intentionally not migrated
    // into the SQL archive. Its local proof must still stop background re-adds.
    fun retiredEntry(id: String): Boolean = store.read(ledger).optJSONArray("rows").objects().any {
        it.getString("kind") == "entry" && it.getString("id") == id
    }

    private fun head(kind: String, id: String): JSONObject? = when {
        kind == "diary" -> store.read("diary:$role:$id")
        store.researchActive(role) -> store.withResearch(role) { it.researchRow(kind, id) }
        kind == "entry" -> store.read("reading-entry:$role:$id")
        else -> store.read(reading).optJSONArray("sources").objects().singleOrNull { it.getString("id") == id }
    }

    private fun finish(pending: JSONArray) {
        for (marker in pending.objects()) {
            RoomRecordPolicy.key(marker)
            val part = marker.getString("kind")
            val id = marker.getString("id")
            if (part == "diary") {
                val scope = "diary:$role:$id"
                val head = store.read(scope)
                if (!head.optBoolean("_room_deleted") && !RoomRecordPolicy.applies(marker, head, role)) continue
                if (!head.optBoolean("_room_deleted")) {
                    archiveDiary(RoomRecordPolicy.archiveCopy(head))
                    store.update(scope) { replace(it, tombstone(id)) }
                }
                removeIndex("diary-index:$role", "items", id)
            } else if (store.researchActive(role)) {
                store.withResearch(role) { archive ->
                    val kind = RoomRecordPolicy.kind(part)
                    val current = archive.researchRow(kind, id)
                    if (current != null && RoomRecordPolicy.applies(marker, current, role)) {
                        if (part == "note" || part == "user_note") {
                            eraseNote(current, part, marker)
                            archive.researchWrite(kind, current)
                        } else archive.researchWrite(kind, tombstone(id))
                    }
                }
            } else if (part == "source") {
                val source = store.read(reading).optJSONArray("sources").objects().singleOrNull { it.getString("id") == id }
                if (source != null && RoomRecordPolicy.applies(marker, source, role)) removeIndex(reading, "sources", id)
            } else {
                val scope = "reading-entry:$role:$id"
                val head = store.read(scope)
                if (!head.optBoolean("_room_deleted") && !RoomRecordPolicy.applies(marker, head, role)) continue
                if (part == "entry") {
                    if (!head.optBoolean("_room_deleted")) store.update(scope) { replace(it, tombstone(id)) }
                    removeIndex(reading, "entries", id)
                } else if (!head.optBoolean("_room_deleted")) {
                    // Clear the legacy brief first. If interrupted, the head
                    // still matches and the pending deletion can safely retry.
                    store.update(reading) { index ->
                        index.optJSONArray("entries").objects().filter { it.getString("id") == id }.forEach { it.remove(part) }
                    }
                    store.update(scope) { eraseNote(it, part, marker) }
                }
            }
        }
        store.update(ledger) { it.remove("pending") }
        AssistantRoom.revision.update { it + 1 }
    }

    private fun archiveDiary(row: JSONObject) {
        val key = "diary:$role:" + row.getString("id") + ":v" + row.getLong("version")
        store.update(key) { old ->
            if (old.length() == 0) replace(old, row)
            else check(old.toString() == row.toString()) { "日记旧稿有冲突，已保留原文。" }
        }
    }

    private fun tombstone(id: String) = JSONObject().put("id", id).put("owner", role).put("_room_deleted", true)

    private fun replace(target: JSONObject, row: JSONObject) {
        target.keys().asSequence().toList().forEach { target.remove(it) }
        row.keys().forEach { target.put(it, row.get(it)) }
    }

    private fun removeIndex(scope: String, field: String, id: String) {
        store.update(scope) { doc ->
            doc.put(field, JSONArray(doc.optJSONArray(field).objects().filterNot { it.getString("id") == id }))
        }
    }

    private fun eraseNote(row: JSONObject, part: String, marker: JSONObject) {
        RoomRecordPolicy.recordNoteRemoval(row, part, marker)
        row.put(part, "").remove(if (part == "note") "ai_note_at" else "user_note_at")
        row.put("_removed_$part", row.optLong("_research_revision"))
        RoomRecordPolicy.edited(row, part)
    }

    fun remove(part: String, id: String, expected: String, ai: Boolean): JSONObject = locked {
        RoomRecordPolicy.validateId(part, id)
        check(AssistantScope.callerId() == null || ai) { "不能代替用户删除。" }
        val kind = RoomRecordPolicy.kind(part)
        if (kind == "diary") {
            if (ai) check(store.read("room:$role").optBoolean("ai_diary")) { "尚未授权自主日记。" }
            check(store.read("diary-index:$role").optJSONArray("items").objects().count { it.getString("id") == id } == 1) {
                "日记已删除或不属于当前助手。"
            }
        }
        val head = head(kind, id)
        check(head != null && head.optString("id") == id && !head.optBoolean("_room_deleted")) { "记录已删除或不属于当前助手。" }
        val token = if (part == "diary") {
            check(head.getLong("version").toString() == expected) { "日记版本已变更，请刷新后确认。" }
            RoomRecordPolicy.proof(part, head)
        } else expected
        enqueue(RoomRecordPolicy.markers(part, head, role, ai, token))
        JSONObject().put("id", id).put("part", part).put("deleted", true).put("saved", true)
    }
}
