package com.ai.assistance.operit.core.companion

import org.json.JSONObject

/** Sparse, one-based user directions. Hidden editor drafts stay out of model requests. */
internal object DreamRoundDirections {
    const val FIELD = "round_directions"

    fun read(selection: JSONObject): Map<Int, String> {
        val rows = selection.optJSONObject(FIELD) ?: return emptyMap()
        return rows.keys().asSequence().associate { it.toInt() to rows.getString(it) }
    }

    fun json(directions: Map<Int, String>): JSONObject = JSONObject().apply {
        directions.forEach { (turn, text) ->
            require(turn in 1..Int.MAX_VALUE / 2) { "轮次须为可用的正整数" }
            if (text.isNotBlank()) put(turn.toString(), text)
        }
    }

    fun enabled(design: JSONObject): Boolean = design.optJSONObject("anchor")?.has(FIELD) == true

    fun current(anchor: JSONObject, turn: Int): String =
        anchor.getJSONObject(FIELD).optString(turn.toString()).ifBlank { "自由发挥，承接已经发生的梦境。" }
}
