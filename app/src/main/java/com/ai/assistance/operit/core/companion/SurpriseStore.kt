package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.util.AppLogger
import org.json.JSONObject
import java.util.UUID

/** Host calls supply the viewer. Neither role, side nor the current time comes from tool arguments. */
internal class SurpriseStore(context: Context) {
    private val store = CompanionStore(context)

    private fun scope(role: String, side: SurpriseSide, wake: Boolean = false): String {
        require(role.isNotBlank() && !role.startsWith("group:") && !role.startsWith("unassigned:")) {
            "请先选择一位独立助手。"
        }
        val caller = AssistantScope.callerId()
        SubjectStateBoundary.authorize(role, caller)
        // A real assistant wake can release gifts in both directions, without opening either.
        require(caller == null || side == SurpriseSide.ASSISTANT || wake) { "不能代替收信人操作。" }
        return "surprises:$role"
    }

    fun execute(
        role: String,
        side: SurpriseSide,
        action: String,
        details: JSONObject = JSONObject()
    ): JSONObject {
        val scope = scope(role, side)
        if (action == "list" || action == "get") {
            return SurpriseMailbox(store.read(scope), side, System.currentTimeMillis(), role).execute(action, details)
        }
        // Keep the role lock through cleanup. A concurrent edit cannot reattach an ID
        // between the last reference disappearing and its file being deleted.
        return store.syncLocked(scope) {
            lateinit var receipt: JSONObject
            var discarded = emptySet<String>()
            store.update(scope) { data ->
                val previous = when (action) {
                    "cancel", "edit", "send", "delete" -> attachments(data)
                    else -> emptySet()
                }
                val box = SurpriseMailbox(data, side, System.currentTimeMillis(), role)
                receipt = box.execute(action, details, if (action == "create") UUID.randomUUID().toString() else null)
                val media = details.optString("media")
                if (media.isNotEmpty()) SurpriseMedia(store.context, role).file(media)
                if (previous.isNotEmpty()) discarded = previous - attachments(data)
            }
            // Delete only after AtomicFile committed. An error must not cause the caller
            // to interpret a completed send as a failure and discard the new drawing.
            for (id in discarded) {
                try {
                    SurpriseMedia(store.context, role).discard(id)
                } catch (e: Exception) {
                    AppLogger.w("Surprises", "Attachment cleanup failed: " + e.javaClass.simpleName)
                }
            }
            receipt
        }
    }

    private fun attachments(data: JSONObject): Set<String> = buildSet {
        if (!data.has("items")) return@buildSet
        val rows = data.getJSONArray("items")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.has("media")) add(row.getString("media"))
            val parts = row.getJSONArray("parts")
            for (j in 0 until parts.length()) {
                val part = parts.getJSONObject(j)
                if (part.has("media")) add(part.getString("media"))
            }
        }
    }

    fun hint(role: String, side: SurpriseSide): String {
        val data = store.read(scope(role, side))
        return SurpriseMailbox(data, side, System.currentTimeMillis(), role).hint()
    }

    fun signal(role: String, side: SurpriseSide, event: String, key: String = "") {
        val scope = scope(role, side, wake = event == "wake")
        // Keep ordinary chapter reads and wake-ups read-only. Hold the same role lock through
        // release, so an egg hidden after this event can't be caught by an earlier signal.
        store.syncLocked(scope) {
            val data = store.read(scope)
            if (SurpriseMailbox(data, side, System.currentTimeMillis(), role).signal(event, key)) {
                store.update(scope) { it.put("items", data.getJSONArray("items")) }
            }
        }
    }
}
