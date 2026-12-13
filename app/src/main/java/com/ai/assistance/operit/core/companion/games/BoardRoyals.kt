package com.ai.assistance.operit.core.companion.games

import kotlin.math.abs

/** Both games share line of sight and self-check validation. The capture rules
 * and stalemate result are distinct. No evaluations or move ordering are used. */
private fun BoardPosition.blockers(from: Int, to: Int): Int {
    val dx = x(to).compareTo(x(from))
    val dy = y(to).compareTo(y(from))
    var count = 0
    var pos = at(x(from) + dx, y(from) + dy)
    while (pos != to) {
        if (cells[pos] != '.') count++
        pos = at(x(pos) + dx, y(pos) + dy)
    }
    return count
}

private fun BoardPosition.pattern(from: Int, to: Int, attack: Boolean): Boolean {
    val piece = cells[from]
    val side = piece.isUpperCase()
    val step = if (side) 1 else -1
    val dx = x(to) - x(from)
    val dy = y(to) - y(from)
    val ax = abs(dx)
    val ay = abs(dy)
    val straight = dx == 0 || dy == 0
    val code = piece.uppercaseChar()
    if (code == 'R') return straight && blockers(from, to) == 0
    if (kind == "xiangqi") {
        val palace = x(to) in 3..5 && (if (side) y(to) <= 2 else y(to) >= 7)
        return when (code) {
            'K' -> (palace && ax + ay == 1) ||
                (attack && dx == 0 && cells[to].uppercaseChar() == 'K' && blockers(from, to) == 0)
            'A' -> palace && ax == 1 && ay == 1
            'B' -> ax == 2 && ay == 2 && (if (side) y(to) < 5 else y(to) >= 5) &&
                cells[(from + to) / 2] == '.'
            'N' -> ax * ay == 2 && cells[at(x(from) + dx / 2, y(from) + dy / 2)] == '.'
            'C' -> straight && blockers(from, to) == (if (cells[to] == '.') 0 else 1)
            'P' -> (dx == 0 && dy == step) ||
                (dy == 0 && ax == 1 && (if (side) y(from) >= 5 else y(from) <= 4))
            else -> false
        }
    }
    return when (code) {
        'K' -> ax <= 1 && ay <= 1
        'Q' -> (straight || ax == ay) && blockers(from, to) == 0
        'B' -> ax == ay && blockers(from, to) == 0
        'N' -> ax * ay == 2
        'P' -> when {
            attack -> ax == 1 && dy == step
            ax == 1 && dy == step -> cells[to] != '.' || to == data.getInt("ep")
            dx != 0 || cells[to] != '.' -> false
            dy == step -> true
            else -> dy == 2 * step && y(from) == (if (side) 1 else 6) && cells[(from + to) / 2] == '.'
        }
        else -> false
    }
}

private fun BoardPosition.attacked(target: Int, by: Boolean): Boolean =
    cells.indices.any { it != target && mine(it, by) && pattern(it, target, attack = true) }

private fun BoardPosition.inCheck(side: Boolean): Boolean =
    attacked(cells.indexOf(if (side) 'K' else 'k'), !side)

private fun BoardPosition.canCastle(from: Int, to: Int): Boolean {
    val side = cells[from].isUpperCase()
    val home = if (side) 0 else 7
    if (from != at(4, home) || y(to) != home) return false
    val short = to > from
    val token = if (short) 'K' else 'Q'
    val right = if (side) token else token.lowercaseChar()
    val rook = at(if (short) 7 else 0, home)
    return right in data.getString("rights") && cells[rook] == (if (side) 'R' else 'r') &&
        blockers(from, rook) == 0 && !inCheck(side) && !attacked((from + to) / 2, !side)
}

private fun BoardPosition.castle(from: Int, to: Int) = kind == "chess" &&
    cells[from].uppercaseChar() == 'K' && abs(x(from) - x(to)) == 2

private fun BoardPosition.push(from: Int, to: Int) {
    if (castle(from, to)) {
        val rook = at(if (to > from) 7 else 0, y(from))
        cells[(from + to) / 2] = cells[rook]
        cells[rook] = '.'
    }
    if (kind == "chess" && cells[from].uppercaseChar() == 'P' && to == data.getInt("ep")) {
        cells[at(x(to), y(from))] = '.'
    }
    cells[to] = cells[from]
    cells[from] = '.'
}

private fun BoardPosition.legal(from: Int, to: Int): Boolean {
    val side = cells[from].isUpperCase()
    if (from == to || mine(to, side) || cells[to].uppercaseChar() == 'K') return false
    if (castle(from, to)) {
        if (!canCastle(from, to)) return false
    } else if (!pattern(from, to, attack = false)) return false
    // Include removal of an en-passant pawn and movement of the rook when
    // checking the resulting position. Otherwise pins can be bypassed.
    val original = cells.copyOf()
    return try {
        push(from, to)
        !inCheck(side)
    } finally {
        original.copyInto(cells)
    }
}

internal fun BoardPosition.chessRightsKey(next: Int): String {
    val target = data.getInt("ep")
    val possible = target >= 0 && cells.indices.any {
        mine(it, next == start) && cells[it].uppercaseChar() == 'P' && x(it) != x(target) && legal(it, target)
    }
    return data.getString("rights") + (if (possible) name(target) else "-")
}

internal fun BoardPosition.royalChoices(): List<String> = choices { from ->
    cells.indices.filter { to -> legal(from, to) }
}

private fun BoardPosition.updateRights(from: Int, to: Int, piece: Char, capture: Boolean) {
    val rights = data.getString("rights").filterNot { flag ->
        val home = if (flag.isUpperCase()) 0 else 7
        val rook = at(if (flag.uppercaseChar() == 'K') 7 else 0, home)
        from == at(4, home) || from == rook || to == rook
    }
    val pawn = piece.uppercaseChar() == 'P'
    data.put("rights", rights)
    data.put("ep", if (pawn && abs(y(to) - y(from)) == 2) (from + to) / 2 else -1)
    data.put("quiet", if (pawn || capture) 0 else data.getInt("quiet") + 1)
}

private fun BoardPosition.insufficient(): Boolean {
    val nonKings = cells.indices.filter { cells[it] != '.' && cells[it].uppercaseChar() != 'K' }
    if (nonKings.isEmpty()) return true
    if (nonKings.size == 1 && cells[nonKings.single()].uppercaseChar() == 'N') return true
    return nonKings.all { cells[it].uppercaseChar() == 'B' } &&
        nonKings.map { (x(it) + y(it)) % 2 }.distinct().size == 1
}

internal fun BoardPosition.royalMove(from: Int, to: Int, promotion: Char?) {
    val piece = cells[from]
    val promotes = kind == "chess" && piece.uppercaseChar() == 'P' && (y(to) == 0 || y(to) == 7)
    require(promotion == null || promotes) { "只有到达底线的兵可以升变" }
    require(legal(from, to)) { "这一步不合法，请检查棋子走法、阻挡和己方是否被将军" }
    val capture = cells[to] != '.'
    push(from, to)
    if (kind == "chess") {
        updateRights(from, to, piece, capture)
        if (promotes) {
            val selected = promotion ?: 'Q'
            cells[to] = if (upper) selected else selected.lowercaseChar()
        }
    }
    val check = inCheck(!upper)
    val mobile = cells.indices.any { p -> mine(p, !upper) && cells.indices.any { q -> legal(p, q) } }
    val notation = name(from) + " → " + name(to) + if (promotes) " 升变为 " + symbol(to) else ""
    when {
        !mobile && check -> finish("将死", turn)
        !mobile && kind == "xiangqi" -> finish("困毙", turn)
        !mobile -> finish("逼和", -1)
        kind == "chess" && insufficient() -> finish("子力不足，和棋", -1)
        kind == "chess" && data.getInt("quiet") >= 100 -> finish("五十回合未吃子或走兵，和棋", -1)
        repeatPosition() -> finish("同一局面出现三次，和棋", -1)
        check -> finish("$notation，将军")
        else -> finish(notation)
    }
}
