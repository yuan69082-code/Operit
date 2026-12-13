package com.ai.assistance.operit.core.companion.games

import com.ai.assistance.operit.core.group.GroupGameEngine as Poker
import com.ai.assistance.operit.core.group.GroupGameEngine.Combo
import org.json.JSONArray
import org.json.JSONObject

/** A two-seat table with no simulated third player. Unused cards are out of play. */
internal object CardPoker {
    private val ranks = listOf("3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A", "2")
    private fun show(cards: List<Int>) = cards.joinToString(" ", transform = Poker::label)
    private fun singles(cards: List<Int>): List<Int> = cards.groupBy(Poker::rank).values
        .filter { it.size % 2 == 1 }.map { it.first() }.shuffled()

    fun deal(s: JSONObject, first: Int) {
        val kind = s.getString("kind")
        val deck = when (kind) {
            "landlord" -> (0..53).shuffled()
            "oldmaid" -> (0..52).shuffled()
            "runfast" -> (0..48).filterNot { it == 44 }.shuffled() // one 2 and three aces
            else -> (0..51).shuffled()
        }
        val n = when (kind) {
            // With a full two-way deal the opponent's entire hand is the
            // complement of one's own. Leave half the deck out of this game.
            "bluff" -> 13
            "runfast" -> 16
            "landlord" -> 17
            else -> 26
        }
        val hands = JSONArray()
        for (seat in 0..1) {
            val cards = deck.subList(seat * n, (seat + 1) * n)
            val hand = if (kind == "oldmaid") {
                singles(if (seat == first) cards + deck.last() else cards)
            } else cards.sorted()
            if (hand.isEmpty()) s.put("winner", seat)
            hands.put(JSONArray(hand))
        }
        s.put("hands", hands).put("turn", first)
        s.put("table", JSONArray())
        if (kind == "landlord") {
            s.put("bottom", JSONArray(deck.takeLast(3))).put("phase", "bid")
                .put("bid", 0).put("bidder", -1).put("bidCount", 0)
        }
    }

    fun view(s: JSONObject, seat: Int, hand: List<Int>, active: Boolean): CardFace {
        val kind = s.getString("kind")
        val actions = mutableListOf<String>()
        val table = s.getJSONArray("table").cardValues()
        val otherSize = s.cardHand(1 - seat).size
        if (kind == "oldmaid") {
            if (active) for (n in 1..otherSize) actions.add("抽 $n")
            return CardFace("从对面背扣的手牌里抽一张。", "同点数自动成对移出，抽完会洗手牌。先空手获胜，剩单张小王的一方输。例：抽 2。", actions)
        }
        if (kind == "bluff") {
            val text = if (table.isEmpty()) "新一轮，自选声明点数" else
                "桌面扣牌 ${table.size} 张，最近一次声明 ${s.getInt("count")} 张 ${s.getString("claim")}"
            if (active) {
                if (table.isEmpty()) actions.addAll(ranks.map { "报 $it {牌}" })
                else {
                    actions.add("质疑")
                    actions.add(if (otherSize == 0) "认可" else "跟 {牌}")
                }
            }
            return CardFace(text, "各 13 张，余牌不参与。每次扣下 1–4 张，首家报点数（例：报 Q 1,3），之后同点数跟牌，可说谎。质疑只翻最近一手，说谎或质疑错的一方收走全部扣牌，另一方先出。出光后须对手认可或质疑失败才胜。", actions)
        }
        if (kind == "landlord" && s.getString("phase") == "bid") {
            val high = s.getInt("bid")
            if (active) {
                actions.add("不叫")
                for (n in high + 1..3) actions.add("叫 $n")
            }
            return CardFace("正在叫分，最高 $high 分。", "各 17 张，另有 3 张底牌，其余不参与。两人各叫一次，最高者拿底牌先出。叫 3 分直接成为地主，都不叫重新发牌。", actions)
        }

        val role = if (kind == "landlord") {
            val name = if (s.getInt("bidder") == seat) "地主" else "农民"
            "你是$name，底牌 ${show(s.getJSONArray("bottom").cardValues())}。"
        } else ""
        val prompt = if (table.isEmpty()) "自由领出" else "上一手 ${show(table)}"
        if (active) {
            val forcedPass = kind == "runfast" && table.isNotEmpty() && !canBeat(hand, runFast(table))
            if (!forcedPass) actions.add("出 {牌}")
            if (table.isNotEmpty() && (kind != "runfast" || forcedPass)) actions.add("过")
        }
        val guide = when (kind) {
            "runfast" -> "16 张跑得快，去双王、三张 2 和一张 A。单、对、三张、三带二（可散）、五连顺起、两连对起、两连三起、四炸。有牌必压，对手剩一张时出单须最大。"
            "climb" -> "争上游，去双王，各 26 张。单、对、三张、三带一或一对、五连顺起、三连对起、两连三起、四炸。可过。"
            "landlord" -> "可单、对、三张、三带一或一对、五连顺起、三连对起、飞机可带翅、四带二或两对、四炸、王炸。可过。"
            else -> error("未知牌局")
        }
        return CardFace(role + prompt, guide + " 3 最小，连牌不含 2 和王。同型等长压大，炸弹例外。先出完胜。", actions)
    }

    fun play(s: JSONObject, seat: Int, command: String): String {
        val hand = s.cardHand(seat)
        return when (val kind = s.getString("kind")) {
            "oldmaid" -> drawFromOther(s, seat, hand, command)
            "bluff" -> bluff(s, seat, hand, command)
            "landlord" -> if (s.getString("phase") == "bid") bid(s, seat, command) else shed(s, seat, kind, hand, command)
            "runfast", "climb" -> shed(s, seat, kind, hand, command)
            else -> error("未知牌局")
        }
    }

    private fun bid(s: JSONObject, seat: Int, command: String): String {
        val value = when (command) {
            "不叫" -> 0
            "叫 1", "叫 2", "叫 3" -> command.last().digitToInt()
            else -> error("请叫 1–3 分或不叫")
        }
        require(value == 0 || value > s.getInt("bid")) { "请高于当前分数或不叫" }
        if (value > 0) s.put("bidder", seat).put("bid", value)
        s.put("bidCount", s.getInt("bidCount") + 1)
        if (s.getInt("bidCount") == 1 && value < 3) {
            s.put("turn", 1 - seat)
            return command
        }
        val landlord = s.getInt("bidder")
        if (landlord < 0) {
            deal(s, seat)
            return "双方不叫，交换先手重新发牌"
        }
        val bottom = s.getJSONArray("bottom").cardValues()
        s.setCardHand(landlord, (s.cardHand(landlord) + bottom).sorted())
        s.put("phase", "play").put("turn", landlord)
        return "$command，${s.getInt("bid")} 分得地主，亮底牌 ${show(bottom)}"
    }

    private fun drawFromOther(s: JSONObject, seat: Int, hand: List<Int>, command: String): String {
        require(command.startsWith("抽 ")) { "请选对方的牌背，例：抽 1" }
        val other = s.cardHand(1 - seat)
        val n = command.substringAfter(' ').toIntOrNull()
        require(n != null && n in 1..other.size) { "请输入对面有效的牌背序号" }
        val draw = other[n - 1]
        val kept = singles(hand + draw)
        s.setCardHand(1 - seat, (other - draw).shuffled())
        s.setCardHand(seat, kept)
        s.put("turn", 1 - seat)
        if (kept.isEmpty()) s.put("winner", seat)
        else if (other.size == 1) s.put("winner", 1 - seat)
        val pair = hand.firstOrNull { Poker.rank(it) == Poker.rank(draw) }
        return if (pair == null) "抽了第 $n 张，未配对" else "抽了第 $n 张，移出 ${show(listOf(pair, draw))}"
    }

    private fun bluff(s: JSONObject, seat: Int, hand: List<Int>, command: String): String {
        val pile = s.getJSONArray("table").cardValues()
        val other = 1 - seat
        val opponent = s.cardHand(other)
        if (command == "质疑" || command == "认可") {
            require(pile.isNotEmpty()) { "首手请先报点数" }
            if (command == "认可") {
                require(opponent.isEmpty()) { "对手还有牌，请跟牌或质疑" }
                s.put("winner", other)
                return "认可最后一手"
            }
            val revealed = pile.takeLast(s.getInt("count"))
            val trueClaim = revealed.all { ranks[Poker.rank(it) - 3] == s.getString("claim") }
            val loser = if (trueClaim) seat else other
            s.setCardHand(loser, (s.cardHand(loser) + pile).sorted())
            s.put("table", JSONArray()).put("turn", 1 - loser)
            s.remove("claim")
            s.remove("count")
            if (trueClaim && opponent.isEmpty()) s.put("winner", other)
            val result = if (trueClaim) "质疑失败，质疑者" else "质疑成功，出牌者"
            return "翻出 ${show(revealed)}，${result}收走 ${pile.size} 张"
        }
        require(opponent.isNotEmpty()) { "对方已出光，请质疑或认可" }
        val claim: String
        val positions: String
        if (pile.isEmpty()) {
            val args = command.split(' ', limit = 3)
            require(args.size == 3 && args[0] == "报" && args[1] in ranks) { "首手请报点数并选牌，例：报 A 1,3" }
            claim = args[1]
            positions = args[2]
        } else {
            require(command.startsWith("跟 ")) { "请选择跟牌或质疑" }
            claim = s.getString("claim")
            positions = command.substringAfter(' ')
        }
        val cards = cardSelection(hand, positions)
        require(cards.size in 1..4) { "每手只能扣 1–4 张" }
        s.setCardHand(seat, hand - cards.toSet())
        s.put("table", JSONArray(pile + cards)).put("count", cards.size).put("claim", claim).put("turn", other)
        return "扣下 ${cards.size} 张，声明是 $claim"
    }

    private fun shed(s: JSONObject, seat: Int, kind: String, hand: List<Int>, command: String): String {
        val last = s.getJSONArray("table").cardValues()
        if (command == "过") {
            require(last.isNotEmpty()) { "领出时不能过" }
            require(kind != "runfast" || !canBeat(hand, runFast(last))) { "跑得快有牌必压" }
            s.put("table", JSONArray()).put("turn", 1 - seat)
            return "过，对方重新领出"
        }
        require(command.startsWith("出 ")) { "请用手牌编号出牌，例：出 1,2" }
        val cards = cardSelection(hand, command.substringAfter(' '))
        fun combo(selected: List<Int>): Combo {
            if (kind == "runfast") return runFast(selected)
            val result = Poker.combo(selected)
            if (kind == "climb") {
                require(result.type in setOf("same1", "same2", "same3", "triple_one", "triple_pair", "straight", "pairs", "plane", "bomb")) {
                    "争上游不含此带牌组合"
                }
            }
            return result
        }
        val now = combo(cards)
        if (kind == "runfast" && cards.size == 1 && s.cardHand(1 - seat).size == 1) {
            require(now.high == Poker.rank(hand.last())) { "对手报单，出单张须用最大牌" }
        }
        require(last.isEmpty() || Poker.beats(now, combo(last))) { "请出相同牌型、张数且更大的牌，或用炸弹" }
        val kept = hand - cards.toSet()
        s.setCardHand(seat, kept)
        s.put("table", JSONArray(cards.sorted())).put("turn", 1 - seat)
        if (kept.isEmpty()) s.put("winner", seat)
        return "出 ${show(cards.sorted())}"
    }

    private fun runFast(cards: List<Int>): Combo {
        val counts = cards.groupingBy(Poker::rank).eachCount().toSortedMap()
        val size = cards.size
        val high = counts.lastKey()
        if (counts.size == 1) return Combo(if (size == 4) "bomb" else "same$size", size, high)
        if (size == 5 && counts.containsValue(3)) return Combo("threeTwo", size, counts.keys.first { counts[it] == 3 })
        require(high <= 14 && counts.size == high - counts.firstKey() + 1 && counts.values.distinct().size == 1) {
            "请检查连牌是否连续，不能带 2"
        }
        val type = when (counts.getValue(high)) {
            1 -> { require(size >= 5) { "顺子至少五张" }; "straight" }
            2 -> "pairs"
            3 -> "plane"
            else -> error("炸弹请分开出")
        }
        return Combo(type, size, high)
    }

    // Check ranks, not hand subsets. This remains bounded even on the first turn.
    private fun canBeat(hand: List<Int>, previous: Combo): Boolean {
        val counts = hand.groupingBy(Poker::rank).eachCount()
        if (counts.any { (rank, count) -> count == 4 && (previous.type != "bomb" || rank > previous.high) }) return true
        if (hand.size < previous.size || previous.type == "bomb") return false
        val width = when (previous.type) {
            "straight" -> 1
            "pairs" -> 2
            "plane" -> 3
            "threeTwo" -> return counts.any { (rank, count) -> rank > previous.high && count >= 3 }
            else -> return counts.any { (rank, count) -> rank > previous.high && count >= previous.size }
        }
        val length = previous.size / width
        return (previous.high + 1..14).any { top ->
            (top - length + 1..top).all { rank -> (counts[rank] ?: 0) >= width }
        }
    }
}
