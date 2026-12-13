package com.ai.assistance.operit.core.companion.games

import org.json.JSONObject

/** Seat 0 is the human and seat 1 is the bound private assistant. The raw
 * state is never a model input. Only the seat projection and public events are. */
internal interface GameRules {
    fun create(kind: String, first: Int): JSONObject
    fun play(state: JSONObject, seat: Int, move: String)
    fun view(state: JSONObject, seat: Int): JSONObject
    fun describe(before: JSONObject, seat: Int, move: String, after: JSONObject): String = move
}
