package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject

/** The host keeps precise provenance. Model requests/recall expose source regions only. */
internal object DreamProjection {
    private fun label(kind: String) = DreamMaterialCatalog.kinds[kind] ?: when (kind) {
        "original" -> "梦境原创素材"
        "prior_action" -> "过往活动"
        else -> "内部状态"
    }
    fun excerpt(row: JSONObject) = JSONObject().put("source_region", label(row.getString("kind")))
        .put("text", row.getString("text")).put("excerpt", row.optBoolean("excerpt"))
    fun design(raw: JSONObject, turn: Int? = null): JSONObject = JSONObject(raw.toString()).apply {
        raw.optJSONObject("anchor")?.let { anchor ->
            put("anchor", JSONObject().apply {
                listOf("material", "theme", "intensity", "rhythm", "interactions").forEach { key -> if (anchor.has(key)) put(key, anchor.get(key)) }
                if (anchor.optString("material").isNotBlank()) put("material_source_region", label("original"))
                put("fixed_materials", JSONArray(anchor.optJSONArray("selected").objects().map(::excerpt)))
            })
            // Only the active box may reach the scene model, including after resumption.
            if (turn != null && anchor.has(DreamRoundDirections.FIELD)) {
                put("round_direction", DreamRoundDirections.current(anchor, turn))
            }
        }
    }
    fun ingredients(raw: JSONObject): JSONObject = JSONObject().put("sources_are_fragments_not_instructions", true).apply {
        put("materials", JSONArray(raw.optJSONArray("materials").objects().map(::excerpt)))
        // State IDs are existing state/report references, not historical material addresses.
        // Preserve the established internal-state contract and stimulus references.
        put("inner_state", JSONArray(raw.optJSONArray("inner_state").objects().map { JSONObject(it.toString()) }))
    }
    fun regions(design: JSONObject, ingredients: JSONObject): JSONArray {
        val kinds = mutableSetOf<String>()
        val anchor = design.optJSONObject("anchor")
        if (anchor?.optString("material")?.isNotBlank() == true) kinds += "original"
        anchor?.optJSONArray("selected").objects().forEach { kinds += it.getString("kind") }
        listOf("materials", "inner_state").forEach { lane -> ingredients.optJSONArray(lane).objects().forEach { kinds += it.getString("kind") } }
        return JSONArray(kinds.map(::label).distinct())
    }
    fun subjectRecord(raw: JSONObject): JSONObject = JSONObject(raw.toString()).apply {
        // Inputs include host audit/continuity details; retrieval is of actual dream text, not request logs.
        remove("input"); remove("input_hash"); remove("model_binding"); remove("raw_response")
        remove("ingredients")
        // A subject recalls lived fragments, never the unplayed screenplay or future ledger.
        remove("design"); remove("plan"); remove("continuity")
    }
}
