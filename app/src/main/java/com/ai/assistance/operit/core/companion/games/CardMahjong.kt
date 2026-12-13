package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject

/** Two-player 108-tile table. Tile codes 0..26 stand for the three suits.
 * A discard stays in the river until claimed. A claim removes exactly that discard. */
internal object CardMahjong {
    private const val DISCARD = "discard"
    private const val REPLY = "reply"
    private val suits = listOf("万", "筒", "条")
    fun label(tile: Int): String = "${tile % 9 + 1}${suits[tile / 9]}"
    private fun show(tiles: List<Int>) = tiles.joinToString("", transform = ::label)
    private fun JSONObject.melds(seat: Int) = getJSONArray("melds").getJSONArray(seat)
    private fun JSONObject.river(seat: Int) = getJSONArray("river").getJSONArray(seat)

    fun deal(s: JSONObject, first: Int) {
        val deck = List(108) { it / 4 }.shuffled()
        val hands = JSONArray()
        for (seat in 0..1) {
            val hand = deck.subList(13 * seat, 13 * (seat + 1))
            hands.put(JSONArray((if (seat == first) hand + deck[26] else hand).sorted()))
        }
        s.put("hands", hands).put("wall", JSONArray(deck.drop(27)))
            .put("river", JSONArray().put(JSONArray()).put(JSONArray()))
            .put("melds", JSONArray().put(JSONArray()).put(JSONArray()))
            .put("phase", DISCARD).put("drawn", deck[26])
    }

    private fun openSets(s: JSONObject, seat: Int, mine: Boolean): String {
        val melds = s.melds(seat)
        return (0 until melds.length()).joinToString(" ") {
            val entry = melds.getJSONObject(it)
            val type = entry.getString("type")
            if (!mine && type == "暗杠") "暗杠" else type + show(entry.getJSONArray("tiles").cardValues())
        }
    }

    fun view(s: JSONObject, seat: Int, hand: List<Int>, active: Boolean): CardFace {
        val moves = mutableListOf<String>()
        val remaining = s.getJSONArray("wall").length()
        val reply = s.getString("phase") == REPLY
        val drawn = s.getInt("drawn")
        val text = buildString {
            append("余牌 $remaining 张")
            if (active && drawn >= 0) append(" · 刚摸到 ${label(drawn)}")
            if (active && reply) append(" · 对方打出 ${label(s.getInt("pending"))}")
            append("\n己方副露 ${openSets(s, seat, true)}　牌河 ${show(s.river(seat).cardValues())}")
            append("\n对方副露 ${openSets(s, 1 - seat, false)}　牌河 ${show(s.river(1 - seat).cardValues())}")
        }
        if (active) {
            if (reply) {
                moves.addAll(reactions(s, seat, hand).keys)
                moves.add(if (remaining > 0) "摸" else "过")
            } else {
                moves.addAll(selfActions(s, seat, hand).keys)
                moves.add("打 {牌}")
            }
        }
        return CardFace(text,
            "万筒条共 108 张，四组面子加一对或门清七对胡。可吃碰杠、点和、自摸，不计番、不抢杠。无可接的牌自动摸，有选择时点摸放弃接牌。末张只可胡或过，打牌例：打 3。",
            moves)
    }

    private fun draw(s: JSONObject, seat: Int) {
        val wall = s.getJSONArray("wall")
        val tile = wall.getInt(wall.length() - 1)
        wall.remove(wall.length() - 1)
        s.setCardHand(seat, (s.cardHand(seat) + tile).sorted())
        s.put("drawn", tile).put("turn", seat).put("phase", DISCARD)
        s.remove("pending")
    }

    // Map each visible choice to the exact tiles required from the player's own hand.
    private fun reactions(s: JSONObject, seat: Int, hand: List<Int>): Map<String, List<Int>> {
        val out = linkedMapOf<String, List<Int>>()
        val tile = s.getInt("pending")
        if (wins(hand + tile, s.melds(seat).length())) out["胡"] = emptyList()
        if (s.getJSONArray("wall").length() == 0) return out
        val matching = hand.filter { it == tile }
        if (matching.size == 3) out["杠"] = matching
        if (matching.size >= 2) out["碰"] = matching.take(2)
        for (low in (tile - 2)..tile) {
            if (low < 0 || low / 9 != tile / 9 || low % 9 > 6) continue
            val run = listOf(low, low + 1, low + 2)
            val needed = run - tile
            if (hand.containsAll(needed)) out["吃 " + show(run)] = needed
        }
        return out
    }

    private fun selfActions(s: JSONObject, seat: Int, hand: List<Int>): Map<String, List<Int>> {
        val out = linkedMapOf<String, List<Int>>()
        if (s.getInt("drawn") < 0) return out
        val melds = s.melds(seat)
        if (wins(hand, melds.length())) out["自摸"] = emptyList()
        if (s.getJSONArray("wall").length() == 0) return out
        for ((tile, group) in hand.groupBy { it }) {
            if (group.size == 4) out["暗杠 " + label(tile)] = group
        }
        for (i in 0 until melds.length()) {
            val entry = melds.getJSONObject(i)
            val tile = entry.getJSONArray("tiles").getInt(0)
            if (entry.getString("type") == "碰" && tile in hand) out["补杠 " + label(tile)] = listOf(tile)
        }
        return out
    }

    fun play(s: JSONObject, seat: Int, command: String): String {
        val hand = s.cardHand(seat)
        if (s.getString("phase") == REPLY) return claim(s, seat, hand, command)
        if (command.startsWith("打 ")) {
            val cards = cardSelection(hand, command.substringAfter(' '))
            require(cards.size == 1) { "每次只能打一张" }
            val tile = cards.single()
            val other = 1 - seat
            s.setCardHand(seat, hand - tile)
            s.river(seat).put(tile)
            s.put("turn", other).put("pending", tile).put("phase", REPLY).put("drawn", -1)
            if (reactions(s, other, s.cardHand(other)).isEmpty()) {
                if (s.getJSONArray("wall").length() == 0) {
                    s.put("winner", -1)
                    return "打 ${label(tile)}，荒牌流局"
                }
                draw(s, other)
            }
            return "打 ${label(tile)}"
        }
        val required = requireNotNull(selfActions(s, seat, hand)[command]) { "请在当前可用的自摸、杠或打牌中选择" }
        if (command == "自摸") {
            s.put("winner", seat)
            return "自摸胡牌"
        }
        val melds = s.melds(seat)
        val tile = required.first()
        if (required.size == 4) {
            melds.put(meld("暗杠", required))
        } else {
            val index = (0 until melds.length()).first {
                val item = melds.getJSONObject(it)
                item.getString("type") == "碰" && item.getJSONArray("tiles").getInt(0) == tile
            }
            melds.put(index, meld("补杠", List(4) { tile }))
        }
        s.setCardHand(seat, hand.minusTiles(required))
        draw(s, seat)
        // Never put the concealed tile or the replacement draw in the public timeline.
        return if (required.size == 4) "暗杠并补牌" else "补杠 ${label(tile)} 并补牌"
    }

    private fun meld(type: String, tiles: List<Int>) =
        JSONObject().put("type", type).put("tiles", JSONArray(tiles.sorted()))

    private fun List<Int>.minusTiles(tiles: List<Int>): List<Int> =
        toMutableList().apply { for (tile in tiles) check(remove(tile)) }

    private fun claim(s: JSONObject, seat: Int, hand: List<Int>, command: String): String {
        val tile = s.getInt("pending")
        if (command == "过" || command == "摸") {
            if (s.getJSONArray("wall").length() == 0) {
                require(command == "过") { "牌墙已空，可胡或过" }
                s.put("winner", -1)
                return "放弃胡牌，荒牌流局"
            }
            draw(s, seat)
            return "放弃接牌，摸一张"
        }
        val required = requireNotNull(reactions(s, seat, hand)[command]) { "不能这样接牌，请按当前可用动作选择" }
        if (command == "胡") {
            s.put("winner", seat)
            return "胡 ${label(tile)}"
        }
        val river = s.river(1 - seat)
        river.remove(river.length() - 1)
        val type = command.substringBefore(' ')
        s.melds(seat).put(meld(type, required + tile))
        s.setCardHand(seat, hand.minusTiles(required))
        s.remove("pending")
        s.put("phase", DISCARD)
        if (command == "杠") draw(s, seat)
        return type + " " + show((required + tile).sorted()) + if (command == "杠") " 并补牌" else ""
    }

    internal fun wins(hand: List<Int>, exposed: Int): Boolean {
        if (exposed !in 0..4 || hand.size != 14 - exposed * 3) return false
        val counts = IntArray(27)
        for (t in hand) {
            if (t !in counts.indices) return false
            counts[t]++
            if (counts[t] > 4) return false
        }
        if (exposed == 0 && counts.all { it % 2 == 0 }) return true
        // Try both decompositions when the first tile can be a triplet or a sequence.
        fun complete(): Boolean {
            val i = counts.indexOfFirst { it != 0 }
            if (i < 0) return true
            if (counts[i] >= 3) {
                counts[i] -= 3
                if (complete()) return true
                counts[i] += 3
            }
            if (i % 9 <= 6 && counts[i + 1] > 0 && counts[i + 2] > 0) {
                for (j in i..i + 2) counts[j]--
                if (complete()) return true
                for (j in i..i + 2) counts[j]++
            }
            return false
        }
        for (eye in counts.indices) {
            if (counts[eye] < 2) continue
            counts[eye] -= 2
            if (complete()) return true
            counts[eye] += 2
        }
        return false
    }
}
