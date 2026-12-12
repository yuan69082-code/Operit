package com.ai.assistance.operit.core.companion

import org.json.JSONObject
import org.json.JSONArray
import org.json.JSONTokener

/** Read-only host port. Never serialized, copied into model output, or used as another writer. */
internal interface InternalStateHistoryAccess {
    fun definition(id: String, version: Int): JSONObject?
    fun definitionChange(id: String, version: Int): JSONObject? = null
    fun latestContact(chat: String?, at: Long): Long?
    fun contacts(chat: String?, after: Long, until: Long): Sequence<Long>
    fun categoryRow(kind: String, id: String): JSONObject? = null
    fun categoryPage(kind: String, offset: Int, limit: Int, parent: String? = null): List<JSONObject> = emptyList()
    fun episodeResidue(data: JSONObject, now: Long, chat: String): JSONArray = JSONArray()
    fun strongDreamEpisode(start: Long, now: Long): JSONObject? = null
    fun categoryCount(kind: String, parent: String? = null): Long = 0L
    fun latestCategoryRow(kind: String, parent: String): JSONObject? = null
    fun experienceOccurrence(id: String, eventId: String): JSONObject? = error("Experience occurrence archive is unavailable")
    fun experienceClassification(id: String, eventId: String): JSONObject? = null
    fun experienceSource(fingerprint: String): JSONObject? = null
    fun relevantInnerRows(input: String, parent: String, limit: Int): List<JSONObject> = emptyList()
    fun relevantSubjectRows(kind: String, input: String, chat: String, limit: Int): List<JSONObject> = emptyList()
}

internal class InternalStateDocument private constructor(
    data: JSONObject,
    val history: InternalStateHistoryAccess,
    detach: Boolean,
) : JSONObject() {
    constructor(data: JSONObject, history: InternalStateHistoryAccess) : this(data, history, true)

    init {
        data.keys().forEach { key -> put(key, if (detach) copyValue(data.get(key)) else normalizeOwned(data.get(key))) }
    }

    companion object {
        fun copy(data: JSONObject): JSONObject = if (data is InternalStateDocument) InternalStateDocument(data, data.history)
            else copyObject(data)

        // Readers already own a fresh parsed tree. Wrapping it must not serialize and parse
        // the entire history again; no other writer retains this tree after the handoff.
        fun takeOwnership(data: JSONObject, history: InternalStateHistoryAccess) = InternalStateDocument(data, history, false)

        // Detach containers and share strings. Preserve the former JSON round trip's numeric
        // representation too: stored-source hashes distinguish 1 from 1.0 in some domains.
        fun copyObject(data: JSONObject): JSONObject = JSONObject().also { out ->
            data.keys().forEach { key -> out.put(key, copyValue(data.get(key))) }
        }

        private fun copyValue(value: Any): Any = when (value) {
            is JSONObject -> copyObject(value)
            is JSONArray -> JSONArray().also { out ->
                for (index in 0 until value.length()) out.put(copyValue(value.get(index)))
            }
            is Number -> normalizedNumber(value)
            else -> value
        }

        // The parser handed this tree exclusively to us. Normalize scalars in place instead
        // of allocating another tree or a whole-document string just to wrap the archive port.
        private fun normalizeOwned(value: Any): Any = when (value) {
            is JSONObject -> value.also { row -> row.keys().forEach { key -> row.put(key, normalizeOwned(row.get(key))) } }
            is JSONArray -> value.also { rows ->
                for (index in 0 until rows.length()) rows.put(index, normalizeOwned(rows.get(index)))
            }
            is Number -> normalizedNumber(value)
            else -> value
        }

        private fun normalizedNumber(value: Number): Any = when (value) {
            is Int -> value
            is Long -> if (value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) value.toInt() else value
            else -> JSONTokener(JSONObject.numberToString(value)).nextValue()
        }

        // Copying can change a numeric token's length (for example Android parses -0 as 0).
        // Inspect scalars only so selection can measure a detached detail without creating it.
        fun numberCopyCharacterDelta(value: Any): Int = when (value) {
            is JSONObject -> value.keys().asSequence().sumOf { key -> numberCopyCharacterDelta(value.get(key)) }
            is JSONArray -> (0 until value.length()).sumOf { index -> numberCopyCharacterDelta(value.get(index)) }
            is Int, is Long -> 0
            is Number -> {
                val normalized = normalizedNumber(value)
                val rendered = when (normalized) {
                    is Number -> JSONObject.numberToString(normalized)
                    is String -> JSONObject.quote(normalized)
                    else -> normalized.toString()
                }
                rendered.length - JSONObject.numberToString(value).length
            }
            else -> 0
        }
    }
}
