package com.ai.assistance.operit.core.companion.games

import java.util.ArrayDeque

private fun opponent(stone: Char) = if (stone == 'X') 'x' else 'X'

internal fun BoardPosition.gomoku(i: Int) {
    require(cells[i] == '.') { "这里已经有棋子了" }
    cells[i] = stone
    fun line(dx: Int, dy: Int): Int {
        var count = 0
        for (sign in listOf(1, -1)) {
            var step = 1
            while (cells.getOrNull(at(x(i) + dx * sign * step, y(i) + dy * sign * step)) == stone) {
                count++
                step++
            }
        }
        return count + 1
    }
    when {
        line(1, 0) >= 5 || line(0, 1) >= 5 || line(1, 1) >= 5 || line(1, -1) >= 5 -> finish("五子连珠", turn)
        '.' !in cells -> finish("棋盘已满，和棋", -1)
        else -> finish("上手 ${name(i)}")
    }
}

internal fun BoardPosition.flips(i: Int, color: Char): List<Int> {
    if (cells[i] != '.') return emptyList()
    val capture = mutableListOf<Int>()
    for (dx in -1..1) for (dy in -1..1) {
        if (dx == 0 && dy == 0) continue
        val ray = mutableListOf<Int>()
        var j = at(x(i) + dx, y(i) + dy)
        while (j >= 0 && cells[j] == opponent(color)) {
            ray.add(j)
            j = at(x(j) + dx, y(j) + dy)
        }
        if (j >= 0 && cells[j] == color) capture.addAll(ray)
    }
    return capture
}

internal fun BoardPosition.reversi(i: Int) {
    val captures = flips(i, stone)
    require(captures.isNotEmpty()) { "落子后至少需要翻转一个对方棋子" }
    cells[i] = stone
    for (p in captures) cells[p] = stone
    val note = "${name(i)} 翻转 ${captures.size} 子"
    fun canPlay(color: Char) = cells.indices.any { flips(it, color).isNotEmpty() }
    when {
        canPlay(opponent(stone)) -> finish(note)
        canPlay(stone) -> finish("$note，对方无棋可走，继续落子", next = turn)
        else -> {
            val black = cells.count { it == 'X' }
            val white = cells.count { it == 'x' }
            finish("黑 $black，白 $white", when {
                black > white -> start
                black < white -> 1 - start
                else -> -1
            })
        }
    }
}

private fun BoardPosition.neighbors(i: Int): List<Int> =
    listOf(at(x(i) - 1, y(i)), at(x(i) + 1, y(i)), at(x(i), y(i) - 1), at(x(i), y(i) + 1)).filter { it >= 0 }

/** Flood a stone chain or an empty territory. Boundary colors include '.' for liberties. */
private fun BoardPosition.region(at: Int): Pair<Set<Int>, Set<Char>> {
    val group = mutableSetOf(at)
    val edge = mutableSetOf<Char>()
    val queue = ArrayDeque<Int>()
    queue.add(at)
    while (queue.isNotEmpty()) {
        for (n in neighbors(queue.removeFirst())) {
            if (cells[n] != cells[at]) edge.add(cells[n])
            else if (group.add(n)) queue.add(n)
        }
    }
    return group to edge
}

private fun BoardPosition.scoreGo() {
    var black = cells.count { it == 'X' }
    var white = cells.count { it == 'x' }
    val seen = mutableSetOf<Int>()
    for (i in cells.indices) {
        if (cells[i] != '.' || i in seen) continue
        val (group, boundary) = region(i)
        seen.addAll(group)
        when (boundary.singleOrNull()) {
            'X' -> black += group.size
            'x' -> white += group.size
        }
    }
    val whiteTotal = white + 7.5
    finish("黑 $black，白 $whiteTotal（含贴目）", if (black > whiteTotal) start else 1 - start)
}

internal fun BoardPosition.go(command: String) {
    if (command == "停一手" || command == "PASS") {
        if (data.getInt("passes") == 1) scoreGo()
        else {
            data.put("passes", 1)
            finish("上一手停着。再停一手即按当前盘面计分")
        }
        return
    }
    val i = point(command)
    require(cells[i] == '.') { "这里已经有棋子了" }
    cells[i] = stone
    var captures = 0
    for (n in neighbors(i)) {
        if (cells[n] != opponent(stone)) continue
        val (group, boundary) = region(n)
        if ('.' !in boundary) {
            for (p in group) cells[p] = '.'
            captures += group.size
        }
    }
    // Only a validated snapshot is ever copied back to the persisted board.
    require('.' in region(i).second) { "此处无气，也不能提子" }
    val position = cells.concatToString()
    val past = data.getJSONObject("positions")
    require(!past.has(position)) { "不能还原已出现的局面，请在别处落子" }
    past.put(position, true)
    data.put("passes", 0)
    finish("${name(i)} 落子，提 $captures 子")
}
