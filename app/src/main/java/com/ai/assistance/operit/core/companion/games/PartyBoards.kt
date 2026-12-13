package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

private fun square(action: String, size: Int): Pair<Int, Int> {
    val x = action.first().uppercaseChar() - 'A'
    val y = action.drop(1).toIntOrNull()
    require(x in 0 until size && y != null && y in 1..size) { "请点选格子，例如 A1" }
    return x to y - 1
}

private fun JSONObject.board(size: Int, cell: (Int, Int) -> String): JSONObject {
    val rows = JSONArray()
    for (y in 0 until size) rows.put(JSONArray(List(size) { x -> cell(x, y) }))
    return put("grid", rows).put("mode", "point")
}

private fun JSONObject.point(seat: Int, total: Int) {
    val score = getJSONArray("score")
    score.put(seat, score.getInt(seat) + 1)
    if (score.getInt(0) + score.getInt(1) == total) {
        put("winner", when {
            score.getInt(0) > score.getInt(1) -> 0
            score.getInt(0) < score.getInt(1) -> 1
            else -> -1
        })
    }
}
private fun points(s: JSONObject, seat: Int): String {
    val score = s.getJSONArray("score")
    return "你 ${score.getInt(seat)} · 对方 ${score.getInt(1 - seat)}"
}

internal object PartyNoughts : PartyGame {
    override fun start(s: JSONObject) { s.put("cells", JSONArray(List(9) { "" })) }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val (x, y) = square(action, 3)
        val cells = s.getJSONArray("cells")
        require(cells.getString(y * 3 + x).isEmpty()) { "此处已经落子" }
        val mark = if (seat == s.firstSeat) "×" else "○"
        cells.put(y * 3 + x, mark)
        val won = listOf(0 to 1, 3 to 1, 6 to 1, 0 to 3, 1 to 3, 2 to 3, 0 to 4, 2 to 2)
            .any { (i, d) -> (0..2).all { cells.getString(i + d * it) == mark } }
        when {
            won -> s.put("winner", seat)
            "" !in cells.partyRows() -> s.put("winner", -1)
            else -> s.passTurn()
        }
        return "$mark 落在 $action"
    }

    override fun show(s: JSONObject, seat: Int) =
        partyView(if (seat == s.firstSeat) "你执 ×" else "你执 ○", "横竖斜三子相连获胜，点空格落子。")
            .board(3) { x, y -> s.getJSONArray("cells").getString(y * 3 + x) }
}

/** Dots occupy even-even positions. Edge slots alternate with dots and box centres. */
internal object PartyDots : PartyGame {
    override fun start(s: JSONObject) {
        s.put("cells", JSONArray(List(49) { i -> if (i % 7 % 2 == 0 && i / 7 % 2 == 0) "●" else "" }))
            .put("score", JSONArray(listOf(0, 0)))
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val (x, y) = square(action, 7)
        val cells = s.getJSONArray("cells")
        val index = x + 7 * y
        require((x + y) % 2 == 1 && cells.getString(index).isEmpty()) { "请点击两点之间还没画线的位置" }
        val horizontal = x % 2 == 1
        cells.put(index, if (horizontal) "━" else "┃")
        var count = 0
        for (d in listOf(-1, 1)) {
            val cx = if (horizontal) x else x + d
            val cy = if (horizontal) y + d else y
            if (cx !in 1..5 || cy !in 1..5) continue
            val c = cx + 7 * cy
            if (listOf(-7, -1, 1, 7).all { cells.getString(c + it).isNotEmpty() }) {
                cells.put(c, if (seat == s.firstSeat) "甲" else "乙")
                s.point(seat, 9)
                count++
            }
        }
        if (count == 0) s.passTurn()
        return "在 $action 连线，围成 $count 格"
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val tag = if (seat == s.firstSeat) "甲" else "乙"
        return partyView("你是$tag · " + points(s, seat),
            "点相邻两点正中间的空位（如 B1）画一条线。围成格子得分并继续走，多者胜。")
            .board(7) { x, y -> s.getJSONArray("cells").getString(x + 7 * y) }
    }
}

internal object PartyMatch : PartyGame {
    override fun start(s: JSONObject) {
        val tiles = listOf("灯", "星", "鱼", "云", "月", "船", "雪", "叶")
        s.put("tiles", JSONArray((tiles + tiles).shuffled())).put("found", JSONArray(List(16) { false }))
            .put("score", JSONArray(listOf(0, 0))).put("up", -1).put("miss", JSONArray())
    }

    override fun move(s: JSONObject, seat: Int, action: String): String {
        val (x, y) = square(action, 4)
        val i = y * 4 + x
        val found = s.getJSONArray("found")
        val up = s.getInt("up")
        require(i != up && !found.getBoolean(i)) { "请选择另一张尚未配对的牌" }
        val tiles = s.getJSONArray("tiles")
        val note = "$action 翻出「${tiles.getString(i)}」"
        s.put("miss", JSONArray())
        if (up < 0) {
            s.put("up", i)
            return note
        }
        s.put("up", -1)
        if (tiles.getString(i) == tiles.getString(up)) {
            found.put(i, true).put(up, true)
            s.point(seat, 8)
            return "$note，配对成功"
        }
        // Both people can see a mismatch until the next flip. Never serialize the unseen deck in a view.
        s.put("miss", JSONArray(listOf(up, i)))
        s.passTurn()
        return "$note，未配对"
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        val miss = s.getJSONArray("miss")
        val up = s.getInt("up")
        val flip = when {
            up >= 0 -> "请翻第二张"
            miss.length() > 0 -> "上一对暂时展示，下次翻牌时盖回"
            else -> "请翻第一张"
        }
        return partyView(points(s, seat) + " · $flip", "每次点一张。相同得一分并继续翻，配对最多者胜。")
            .board(4) { x, y ->
                val i = 4 * y + x
                val tile = s.getJSONArray("tiles").getString(i)
                when {
                    s.getJSONArray("found").getBoolean(i) -> "✓$tile"
                    up == i || (0 until miss.length()).any { i == miss.getInt(it) } -> tile
                    else -> "？"
                }
            }
    }
}

internal object PartyFlight : PartyGame {
    override fun start(s: JSONObject) {
        s.put("planes", JSONArray(List(4) { -1 })).put("die", 0)
    }

    private fun options(s: JSONObject, seat: Int): List<String> {
        val die = s.getInt("die")
        if (die == 0) return listOf("掷骰")
        return (1..2).filter {
            val pos = s.getJSONArray("planes").getInt(seat * 2 + it - 1)
            pos in 0..23 || (pos < 0 && die >= 5)
        }.map { "飞$it" }
    }

    private fun runway(seat: Int, p: Int) = (p + seat * 12) % 24 + 1

    override fun move(s: JSONObject, seat: Int, action: String): String {
        require(action in options(s, seat)) { "请选择本轮可用动作" }
        if (action == "掷骰") {
            val die = Random.nextInt(1, 7)
            s.put("die", die)
            if (options(s, seat).isEmpty()) {
                s.put("die", 0)
                s.passTurn()
                return "掷出 $die，不能起飞"
            }
            return "掷出 $die"
        }
        val planes = s.getJSONArray("planes")
        val i = seat * 2 + action.last().digitToInt() - 1
        val die = s.getInt("die")
        val old = planes.getInt(i)
        val pos = when {
            old < 0 -> 0
            old + die > 24 -> 48 - old - die
            else -> old + die
        }
        planes.put(i, pos)
        var captured = 0
        for (j in 0..1) {
            val other = (1 - seat) * 2 + j
            val p = planes.getInt(other)
            if (pos < 24 && p in 0..23 && runway(seat, pos) == runway(1 - seat, p)) {
                planes.put(other, -1)
                captured++
            }
        }
        s.put("die", 0)
        if ((0..1).all { planes.getInt(seat * 2 + it) == 24 }) s.put("winner", seat)
        else if (die != 6) s.passTurn()
        val where = if (pos == 24) "到达终点" else "到跑道 ${runway(seat, pos)}"
        return "$action · $where，撞回 $captured 架"
    }

    override fun show(s: JSONObject, seat: Int): JSONObject {
        fun fleet(player: Int) = (0..1).joinToString(" · ") {
            val p = s.getJSONArray("planes").getInt(2 * player + it)
            val label = when (p) {
                -1 -> "机场"
                24 -> "已抵达"
                else -> "跑道 ${runway(player, p)}，余 ${24 - p} 格"
            }
            "${it + 1} 号 $label"
        }
        return partyView("你 · ${fleet(seat)}\n对方 · ${fleet(1 - seat)}\n骰点 ${s.getInt("die")}",
            "双机短程。5 或 6 可起飞到起点，掷 6 再掷。环形跑道 24 格，同格撞回对手，越终点折返。两架先抵达者胜。",
            *options(s, seat).toTypedArray())
    }
}
