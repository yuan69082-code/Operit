package com.ai.assistance.operit.core.companion.games

import org.json.JSONArray
import org.json.JSONObject

/** Uppercase pieces always belong to the starting side. The seat taking that
 * side can change on a rematch. Coordinates are fixed for both participants. */
internal object BoardRules : GameRules {
    override fun create(kind: String, first: Int): JSONObject {
        require(first in 0..1)
        val board = when (kind) {
            "gomoku" -> ".".repeat(225)
            "go" -> ".".repeat(81)
            "reversi" -> ".".repeat(27) + "xX" + ".".repeat(6) + "Xx" + ".".repeat(27)
            "chess" -> "RNBQKBNRPPPPPPPP" + ".".repeat(32) + "pppppppprnbqkbnr"
            "xiangqi" -> "RNBAKABNR........." + ".C.....C." + "P.P.P.P.P" + ".".repeat(18) +
                "p.p.p.p.p" + ".c.....c." + ".........rnbakabnr"
            "halma" -> starBoard()
            "jungle" -> "L.....T.D...C.R.P.W.E" + ".".repeat(21) + "e.w.p.r.c...d.t.....l"
            else -> error("没有这种棋局")
        }
        val state = JSONObject().put("kind", kind).put("first", first).put("turn", first)
            .put("board", board).put("note", "")
        if (kind == "go") {
            state.put("passes", 0).put("positions", JSONObject().put(board, true))
        }
        if (kind == "chess") state.put("rights", "KQkq").put("ep", -1).put("quiet", 0)
        if (kind in setOf("chess", "xiangqi", "jungle", "halma")) {
            state.put("repetitions", JSONObject())
            BoardPosition(state).repeatPosition(first)
        }
        return state
    }

    override fun play(state: JSONObject, seat: Int, move: String) {
        require(!state.has("winner")) { "这盘棋已经结束" }
        require(state.getInt("turn") == seat) { "还没轮到你" }
        val board = BoardPosition(state)
        val command = move.trim().uppercase()
        when (board.kind) {
            "gomoku" -> board.gomoku(board.point(command))
            "go" -> board.go(command)
            "reversi" -> board.reversi(board.point(command))
            else -> {
                val promotion = if (command.contains('=')) {
                    val piece = command.substringAfter('=').singleOrNull()
                    require(board.kind == "chess" && piece != null && piece in "QRBN") {
                        "升变时在终点后填写 =Q、=R、=B 或 =N"
                    }
                    piece
                } else null
                val ends = command.substringBefore('=').split('-')
                require(ends.size == 2) { "请用起点-终点，例如 A1-B2" }
                val from = board.point(ends[0])
                val to = board.point(ends[1])
                require(board.mine(from)) { "起点没有你的棋子" }
                require(from != to && !board.mine(to)) { "终点不能是己方棋子" }
                when (board.kind) {
                    "halma" -> board.halma(from, to)
                    "jungle" -> board.jungle(from, to)
                    "chess", "xiangqi" -> board.royalMove(from, to, promotion)
                    else -> error("无法识别的棋局")
                }
            }
        }
        state.put("board", board.cells.concatToString())
    }

    override fun view(state: JSONObject, seat: Int): JSONObject {
        require(seat in 0..1)
        val board = BoardPosition(state)
        val first = state.getInt("first") == seat
        val side = when (board.kind) {
            "gomoku", "go", "reversi" -> if (first) "黑方 ●" else "白方 ○"
            "chess" -> if (first) "白方 ♔" else "黑方 ♚"
            "xiangqi" -> if (first) "红方 帅" else "黑方 将"
            "halma", "jungle" -> if (first) "红方" else "蓝方"
            else -> error("无法识别的棋局")
        }
        val rules = when (board.kind) {
            "gomoku" -> "自由五子棋，横竖斜率先连成至少五子获胜，无禁手。"
            "go" -> "九路围棋，禁自杀与全局同形，先提尽死子再停一手。连续停两手按子与空计分，白贴 7.5 目。"
            "reversi" -> "夹住对方棋子才能落子，横竖斜均可翻转，无棋可走自动让行，结束时子多者胜。"
            "xiangqi" -> "红方在上，兵向行号增大的方向走。马蹩腿、象塞眼、炮隔子、将帅不能照面。将死或困毙获胜。"
            "chess" -> "白方在上，白兵向行号增大的方向走。王走两格易位，兵默认升后，可指定如 A7-A8=N。逼和、子力不足或双方各 50 步未吃子未走兵判和。"
            "halma" -> "红方在上。沿六个方向走一步，或隔相邻一子连续跳，直接点终点。十子先全部到达对面三角区获胜。"
            "jungle" -> "红方在上。象狮虎豹狼狗猫鼠，大吃小，同级互吃，鼠吃象，象不能吃鼠。鼠能下河，狮虎可跳过无鼠阻拦的水道。敌方陷阱内失去战力。占兽穴或使对手无棋可走获胜。"
            else -> error("无法识别的棋局")
        }
        val single = board.kind in setOf("gomoku", "go", "reversi")
        val action = if (single) "点击落子，如 D3。" else "点起点和终点，如 A1-B2。同一局面同方走第三次出现判和。"
        val grid = JSONArray()
        repeat(board.height) { row ->
            val line = JSONArray()
            repeat(board.width) { col -> line.put(board.symbol(row * board.width + col)) }
            grid.put(line)
        }
        val info = JSONObject().put("grid", grid).put("mode", if (single) "point" else "pair")
            .put("text", listOf("你是$side", state.getString("note")).filter { it.isNotBlank() }.joinToString(" · "))
            .put("guide", "左上为 A1。$action$rules")
        if (board.kind == "jungle") {
            val terrain = JSONArray()
            repeat(board.height) { y -> terrain.put(JSONArray(List(board.width) { x -> board.terrain(board.at(x, y)) })) }
            info.put("terrain", terrain)
        }
        if (!state.has("winner") && seat == board.turn) {
            if (board.kind == "go") info.put("moves", JSONArray().put("停一手"))
            // Only rules, never an engine's ranking or suggested strategy.
            val legal = when (board.kind) {
                "reversi" -> board.cells.indices.filter { board.flips(it, board.stone).isNotEmpty() }.map(board::name)
                "chess", "xiangqi" -> board.royalChoices()
                "halma" -> board.choices(board::jumps)
                "jungle" -> board.choices(board::animalTargets)
                else -> emptyList()
            }
            if (legal.size in 1..150) info.put("legal", JSONArray(legal))
        }
        return info
    }
}

internal class BoardPosition(val data: JSONObject) {
    val kind = data.getString("kind")
    val turn = data.getInt("turn")
    val start = data.getInt("first")
    val upper = turn == start
    val stone = if (upper) 'X' else 'x'
    val cells = data.getString("board").toCharArray()
    val width = when (kind) {
        "gomoku" -> 15
        "go", "xiangqi" -> 9
        "reversi", "chess" -> 8
        "jungle" -> 7
        "halma" -> 13
        else -> error("无法识别的棋局")
    }
    val height = cells.size / width
    fun x(i: Int) = i % width
    fun y(i: Int) = i / width
    fun at(x: Int, y: Int): Int = if (x in 0 until width && y in 0 until height) y * width + x else -1
    fun name(i: Int) = ('A' + x(i)).toString() + (y(i) + 1)
    fun point(raw: String): Int {
        val row = raw.drop(1).toIntOrNull()
        require(raw.length in 2..3 && raw[0] in 'A'..'Z' && row != null && row in 1..height) {
            "请用字母列和数字行，例如 A1"
        }
        val i = at(raw[0] - 'A', row - 1)
        require(i >= 0 && cells[i] != '#') { "请选棋盘内的格子" }
        return i
    }

    fun mine(i: Int, side: Boolean = upper) = cells[i].isLetter() && cells[i].isUpperCase() == side

    fun finish(note: String = "", winner: Int? = null, next: Int = 1 - turn) {
        data.put("note", note).put("turn", next)
        if (winner != null) data.put("winner", winner)
    }

    fun repeatPosition(next: Int = 1 - turn): Boolean {
        val special = if (kind == "chess") chessRightsKey(next) else ""
        val key = cells.concatToString() + next + special
        val repeats = data.getJSONObject("repetitions")
        val count = repeats.optInt(key) + 1
        repeats.put(key, count)
        return count >= 3
    }

    fun choices(targets: (Int) -> List<Int>): List<String> = cells.indices.filter { mine(it) }.flatMap { from ->
        targets(from).map { to -> name(from) + "-" + name(to) }
    }

    fun symbol(i: Int): String {
        val piece = cells[i]
        if (kind == "jungle") return animalSymbol(i)
        if (piece == '.') return "·"
        if (piece == '#') return ""
        return when (kind) {
            "chess" -> "♔♕♖♗♘♙♚♛♜♝♞♟"["KQRBNPkqrbnp".indexOf(piece)].toString()
            "xiangqi" -> "帅仕相俥傌炮兵将士象車馬砲卒"["KABRNCPkabrncp".indexOf(piece)].toString()
            "halma" -> if (piece == 'X') "红" else "蓝"
            else -> if (piece == 'X') "●" else "○"
        }
    }
}
