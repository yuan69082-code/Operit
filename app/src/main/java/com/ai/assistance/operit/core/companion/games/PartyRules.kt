package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject

/** Save the private state on the host. Only the output of view and describe is public to a player. */
internal object PartyRules : GameRules {
    private fun game(kind: String): PartyGame = when (kind) {
        "soup", "who", "questions", "words" -> PartyRiddle
        "bulls" -> PartyBulls
        "draw" -> PartyDrawing
        "idiom" -> PartyIdiom
        "truth" -> PartyTruth
        "sync", "know" -> PartyChoice
        "tictactoe" -> PartyNoughts
        "dots" -> PartyDots
        "match" -> PartyMatch
        "flight" -> PartyFlight
        "escape" -> PartyEscape
        "mystery", "case" -> PartyInvestigation
        "adventure" -> PartyAdventure
        else -> throw IllegalArgumentException("未知双人玩法")
    }

    override fun create(kind: String, first: Int): JSONObject {
        require(first in 0..1)
        return JSONObject().put("kind", kind).put("first", first).put("turn", first).put("last", "")
            .also { game(kind).start(it) }
    }

    override fun play(state: JSONObject, seat: Int, move: String) {
        require(!state.has("winner")) { "本局已结束" }
        require(seat in 0..1 && state.getInt("turn") == seat) { "还没轮到你" }
        val action = move.trim()
        require(action.length in 1..800) { "请填写 1 至 800 字的操作" }
        // Each rule returns its public description. A raw move may be a secret answer.
        val description = game(state.kind).move(state, seat, action)
        state.put("last", description)
    }

    override fun describe(before: JSONObject, seat: Int, move: String, after: JSONObject): String =
        after.getString("last")

    override fun view(state: JSONObject, seat: Int): JSONObject {
        require(seat in 0..1)
        val view = game(state.kind).show(state, seat)
        val canAct = !state.has("winner") && state.getInt("turn") == seat
        if (!canAct) view.remove("moves")
        val last = state.getString("last")
        if (last.isNotBlank()) view.put("text", view.getString("text") + "\n上一步 · " + last)
        return view.put("canAct", canAct)
    }
}

internal interface PartyGame {
    fun start(s: JSONObject) {}
    fun move(s: JSONObject, seat: Int, action: String): String
    fun show(s: JSONObject, seat: Int): JSONObject
}

internal val JSONObject.kind get() = getString("kind")
internal val JSONObject.firstSeat get() = getInt("first")
internal fun JSONObject.passTurn() { put("turn", 1 - getInt("turn")) }

internal fun partyView(text: String, guide: String, vararg moves: String): JSONObject =
    JSONObject().put("text", text).put("guide", guide).put("moves", JSONArray(moves.toList()))

internal fun String.partyAnswer(prefix: String, limit: Int = 200): String {
    val text = removePrefix(prefix).trim()
    require(startsWith(prefix) && text.length in 1..limit) { "请输入「$prefix 内容」，限 $limit 字" }
    return text
}

internal fun JSONArray.partyRows(): List<String> = (0 until length()).map { getString(it) }
