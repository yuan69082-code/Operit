package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject

/** A visible link points to one saved revision in one assistant's journal. */
internal data class PrivateRecordReference(
    val kind: String,
    val id: String,
    val version: Long,
) {
    companion object {
        private val readableKinds = setOf("thought", "episode", "experience", "direction", "decision", "feedback")

        fun read(role: String, reference: JSONObject): PrivateRecordReference? {
            if (role.isBlank() || reference.optString("owner") != role || reference.optBoolean("private_original_omitted")) return null
            val kind = reference.optString("kind").takeIf { it in readableKinds } ?: return null
            val id = (reference.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return null
            val version = revision(reference) ?: return null
            return PrivateRecordReference(kind, id, version)
        }

        private fun revision(row: JSONObject): Long? {
            val number = row.opt("version") as? Number ?: return null
            return number.toLong().takeIf { it > 0 && it.toDouble() == number.toDouble() }
        }
    }

    fun visibleRecord(role: String, chat: String, row: JSONObject): Boolean =
        row.optString("owner") == role && row.optString("storage_kind") == kind &&
            row.optString("id") == id && revision(row) != null &&
            row.optString("local_chat") in setOf("", chat) && !row.optString("parent").startsWith("group:") &&
            !row.optBoolean("withdrawn") && !row.optBoolean("private_original_omitted")

    fun originalIn(role: String, chat: String, page: JSONObject): JSONObject? {
        val rows = page.optJSONArray("items") ?: return null
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (visibleRecord(role, chat, row) && row.optLong("version") == version) return row
        }
        return null
    }
}
