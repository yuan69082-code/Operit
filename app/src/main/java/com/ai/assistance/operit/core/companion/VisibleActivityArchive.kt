package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal enum class VisibleActivitySource { NOTES, WAKING_NOTES, RUN_LOG }

internal data class VisibleActivityKey(val kind: String, val id: String)

/** Take a stable view of IDs only. Read the current contents of each ID on demand. */
internal class VisibleActivityBrowse(
    val role: String,
    val source: VisibleActivitySource,
    private val keys: List<VisibleActivityKey>,
) {
    fun keysAt(offset: Int): List<VisibleActivityKey> {
        require(offset in 0..keys.size)
        return keys.subList(offset, offset + minOf(8, keys.size - offset))
    }

    fun nextOffset(offset: Int): Int? = (offset + keysAt(offset).size).takeIf { it < keys.size }
}

internal class VisibleActivityArchive(private val context: Context) {
    private val store = CompanionStore(context)

    fun open(role: String, source: VisibleActivitySource): VisibleActivityBrowse =
        VisibleActivityBrowse(role, source, store.visibleActivityKeys(role, source))

    fun page(browse: VisibleActivityBrowse, offset: Int): JSONObject {
        val records = store.visibleActivityRows(browse.role, browse.keysAt(offset))
        val visible = if (browse.source == VisibleActivitySource.RUN_LOG) {
            AutonomousJournal(context).augmentVisibleRuns(browse.role, records)
        } else records
        return JSONObject().put("items", JSONArray(visible))
            .put("next_offset", browse.nextOffset(offset) ?: JSONObject.NULL)
    }
}
