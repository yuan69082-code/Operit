package com.ai.assistance.operit.core.companion.games

import java.util.ArrayDeque

/** The 121 holes are projected onto alternating rows, with odd rows shifted
 * half a cell. Transform to doubled horizontal coordinates for diagonal jumps. */
internal fun starBoard(): String = buildString {
    val widths = listOf(1, 2, 3, 4, 13, 12, 11, 10, 9, 10, 11, 12, 13, 4, 3, 2, 1)
    widths.forEachIndexed { y, width ->
        val start = (13 - width) / 2
        for (x in 0..12) append(when {
            x !in start until start + width -> '#'
            y < 4 -> 'X'
            y > 12 -> 'x'
            else -> '.'
        })
    }
}

private val starDirections = listOf(-2 to 0, 2 to 0, -1 to 1, 1 to 1, -1 to -1, 1 to -1)
internal fun BoardPosition.jumps(from: Int): List<Int> {
    val steps = mutableSetOf<Int>()
    val visited = mutableSetOf(from)
    val queue = ArrayDeque<Int>()
    queue.add(from)
    while (queue.isNotEmpty()) {
        val p = queue.removeFirst()
        val row = y(p)
        val horizontal = x(p) * 2 + row % 2
        for ((dx, dy) in starDirections) {
            val nearY = row + dy
            val near = at((horizontal + dx - nearY % 2) / 2, nearY)
            if (near < 0 || near == from || cells[near] == '#') continue
            if (cells[near] == '.') {
                if (p == from) steps.add(near)
                continue
            }
            val far = at(x(p) + dx, row + dy * 2)
            if (far >= 0 && cells[far] == '.' && visited.add(far)) {
                steps.add(far)
                queue.add(far)
            }
        }
    }
    return steps.toList()
}

internal fun BoardPosition.halma(from: Int, to: Int) {
    require(to in jumps(from)) { "只能相邻走一步，或隔着相邻的棋子连续跳到空位" }
    cells[from] = '.'
    cells[to] = stone
    val home = if (upper) 13..16 else 0..3
    when {
        cells.indices.all { cells[it] != stone || y(it) in home } -> finish("十子到达对面三角区", turn)
        repeatPosition() -> finish("同一局面出现三次，和棋", -1)
        else -> finish("${name(from)} → ${name(to)}")
    }
}

private const val RANKS = "RCDWPTLE"
private const val NAMES = "鼠猫狗狼豹虎狮象"
private val orthogonal = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
private fun BoardPosition.river(i: Int) = y(i) in 3..5 && x(i) in 1..5 && x(i) != 3
private fun BoardPosition.den(i: Int) = x(i) == 3 && (y(i) == 0 || y(i) == 8)
private fun BoardPosition.trap(i: Int): Boolean {
    val row = y(i)
    val col = x(i)
    return ((row == 0 || row == 8) && (col == 2 || col == 4)) || ((row == 1 || row == 7) && col == 3)
}

internal fun BoardPosition.terrain(i: Int) = when {
    river(i) -> "水"
    den(i) -> "穴"
    trap(i) -> "陷"
    else -> ""
}

internal fun BoardPosition.animalSymbol(i: Int): String {
    if (cells[i] == '.') return terrain(i).ifEmpty { "·" }
    return (if (cells[i].isUpperCase()) "红" else "蓝") + NAMES[RANKS.indexOf(cells[i].uppercaseChar())]
}

private fun BoardPosition.canTake(from: Int, to: Int): Boolean {
    if (river(from) != river(to)) return false
    val animal = cells[from].uppercaseChar()
    val prey = cells[to].uppercaseChar()
    val firstSide = cells[from].isUpperCase()
    if (trap(to) && (y(to) <= 1) == firstSide) return true
    if (animal == 'R' && prey == 'E') return true
    if (animal == 'E' && prey == 'R') return false
    return RANKS.indexOf(animal) >= RANKS.indexOf(prey)
}

internal fun BoardPosition.animalTargets(from: Int): List<Int> {
    val side = cells[from].isUpperCase()
    val animal = cells[from].uppercaseChar()
    val targets = mutableListOf<Int>()
    for ((dx, dy) in orthogonal) {
        var target = at(x(from) + dx, y(from) + dy)
        if (target < 0) continue
        if (river(target) && animal != 'R') {
            if (animal != 'L' && animal != 'T') continue
            while (river(target) && cells[target] == '.') target = at(x(target) + dx, y(target) + dy)
            if (river(target)) continue
        }
        if (den(target) && (y(target) == 0) == side) continue
        if (cells[target] == '.' || (!mine(target, side) && canTake(from, target))) targets.add(target)
    }
    return targets
}

internal fun BoardPosition.jungle(from: Int, to: Int) {
    require(to in animalTargets(from)) { "这只动物不能这样走，请检查河道、兽穴和大小关系" }
    val action = animalSymbol(from) + " " + name(from) + " → " + name(to)
    cells[to] = cells[from]
    cells[from] = '.'
    when {
        den(to) -> finish("攻入对方兽穴", turn)
        cells.indices.none { mine(it, !upper) && animalTargets(it).isNotEmpty() } -> finish("对手无棋可走", turn)
        repeatPosition() -> finish("同一局面出现三次，和棋", -1)
        else -> finish(action)
    }
}
