package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** Read-only host port. Never serialized, copied into model output, or used as another writer. */
internal interface InternalStateHistoryAccess {
    fun definition(id: String, version: Int): JSONObject?
    fun definitionChange(id: String, version: Int): JSONObject? = null
    fun latestContact(chat: String?, at: Long): Long?
    fun contacts(chat: String?, after: Long, until: Long): Sequence<Long>
    fun categoryRow(kind: String, id: String): JSONObject? = null
    fun categoryPage(kind: String, offset: Int, limit: Int, parent: String? = null): List<JSONObject> = emptyList()
    fun strongDreamEpisode(start: Long, now: Long): JSONObject? = null
    fun categoryCount(kind: String, parent: String? = null): Long = 0L
    fun latestCategoryRow(kind: String, parent: String): JSONObject? = null
    fun experienceOccurrence(id: String, eventId: String): JSONObject? = error("Experience occurrence archive is unavailable")
    fun experienceSource(fingerprint: String): JSONObject? = null
    fun relevantInnerRows(input: String, parent: String, limit: Int): List<JSONObject> = emptyList()
    fun relevantSubjectRows(kind: String, input: String, chat: String, limit: Int): List<JSONObject> = emptyList()
}

internal class InternalStateDocument(data: JSONObject, val history: InternalStateHistoryAccess) : JSONObject(data.toString()) {
    companion object {
        fun copy(data: JSONObject): JSONObject = if (data is InternalStateDocument) InternalStateDocument(data, data.history)
            else JSONObject(data.toString())
    }
}
