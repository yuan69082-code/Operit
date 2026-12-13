package com.ai.assistance.operit.core.companion.games

import com.ai.assistance.operit.core.group.GroupGameEngine
import org.json.JSONArray
import org.json.JSONObject

/** The complete deck lives in the saved position. Build each private view from an
 * allowlist, including on replay. Neither a raw command nor the state is a public event. */
internal object CardRules : GameRules {
    override fun create(kind: String, first: Int): JSONObject {
        require(first in 0..1) { "请指定先手" }
        val state = JSONObject().put("kind", kind).put("turn", first)
        when (kind) {
            "mahjong" -> CardMahjong.deal(state, first)
            "landlord", "runfast", "climb", "oldmaid", "bluff" -> CardPoker.deal(state, first)
            else -> error("未知的牌类游戏")
        }
        return state
    }

    override fun play(state: JSONObject, seat: Int, move: String) {
        require(!state.has("winner")) { "本局已经结束" }
        require(seat in 0..1 && seat == state.getInt("turn")) { "请等待自己的回合" }
        val command = move.trim()
        require(command.length in 1..200) { "请输入一条有效的出牌指令" }
        val announcement = if (state.getString("kind") == "mahjong") {
            CardMahjong.play(state, seat, command)
        } else {
            CardPoker.play(state, seat, command)
        }
        state.put("cardEvent", announcement)
    }

    override fun view(state: JSONObject, seat: Int): JSONObject {
        require(seat in 0..1) { "未知玩家" }
        val tiles = state.getString("kind") == "mahjong"
        val hand = state.cardHand(seat)
        val active = state.getInt("turn") == seat && !state.has("winner")
        val face = if (tiles) CardMahjong.view(state, seat, hand, active)
            else CardPoker.view(state, seat, hand, active)
        val labels = hand.map { if (tiles) CardMahjong.label(it) else GroupGameEngine.label(it) }
        val instructions = if (face.moves.any { "{牌}" in it })
            " 手牌从 1 编号，选牌后点动作，或将{牌}替换为序号，多张用逗号分隔。" else ""
        return JSONObject()
            .put("text", "对方剩 " + state.cardHand(1 - seat).size + " 张 · " + face.text)
            .put("guide", face.guide + instructions)
            .put("hand", JSONArray(labels))
            .put("moves", JSONArray(face.moves))
    }

    override fun describe(before: JSONObject, seat: Int, move: String, after: JSONObject): String =
        after.getString("cardEvent")
}

internal data class CardFace(val text: String, val guide: String, val moves: List<String>)

internal fun JSONArray.cardValues(): List<Int> = List(length()) { getInt(it) }
internal fun JSONObject.cardHand(seat: Int) = getJSONArray("hands").getJSONArray(seat).cardValues()
internal fun JSONObject.setCardHand(seat: Int, hand: List<Int>) {
    getJSONArray("hands").put(seat, JSONArray(hand))
}

/** Validate every index before touching the actual hand. Tile labels may legitimately repeat. */
internal fun cardSelection(hand: List<Int>, input: String): List<Int> {
    val indices = input.trim().replace('，', ',').split(',')
    require(indices.size in 1..hand.size) { "请检查所选牌数" }
    val cards = indices.map {
        val index = it.trim().toIntOrNull()
        require(index != null && index in 1..hand.size) { "请用 1 到 ${hand.size} 的手牌序号" }
        index - 1
    }
    require(cards.distinct().size == cards.size) { "同一张牌只能选一次" }
    return cards.map { hand[it] }
}
