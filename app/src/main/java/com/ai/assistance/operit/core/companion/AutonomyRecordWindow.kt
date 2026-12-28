package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONArray
import org.json.JSONObject

/** One reader per open UI list. Keep just the ordered IDs, never a snapshot of private bodies.
 * Updates can move a row ahead of the live OFFSET. Always resolve these same IDs in their original
 * role and parent, including the latest withdrawal. Refresh deliberately starts a new list.
 */
internal class AutonomyRecordWindow(
    context: Context, private val role: String, private val kind: String, private val parent: String = "private"
) {
    private class Window { var keys: List<Pair<String, String>>? = null }
    @Volatile private var window = Window()
    private val store by lazy { CompanionStore(context) }

    fun reset() { window = Window() }

    /** Call on IO. Each page holds the regular role lock, never across gestures. */
    fun page(offset: Int): JSONObject {
        check(AssistantScope.callerId() == null)
        require(offset >= 0)
        val selected = window
        return store.syncLocked(SubjectStateBoundary.scope(role, "internal-state")) {
            store.syncArchive(role).use { archive ->
                val keys = selected.keys ?: archive.visibleRecordKeys(kind, parent).also { selected.keys = it }
                val from = minOf(offset, keys.size)
                val end = from + minOf(8, keys.size - from)
                val rows = JSONArray()
                for (index in from until end) {
                    val (storage, id) = keys[index]
                    val current = archive.categoryRow(storage, id) ?: continue
                    if (current.optString("id") != id || current.optString("owner") != role ||
                        current.optString("parent") != parent) continue
                    if (kind == "visible_runs") {
                        // A passive peer copy and a local run may share their logical ID.
                        // Keep that value unmodified and give list rendering a separate key.
                        current.put("record_key", "$storage:$id")
                        describePeerRun(current) { archive.categoryRow("peer_checkpoint", it) }
                    }
                    val row = if (kind == "activity_part") CalendarActivityReceipt.present(role, current) else current
                    rows.put(row)
                }
                JSONObject().put("items", rows).put("next_offset", if (end < keys.size) end else JSONObject.NULL)
            }
        }
    }
}
