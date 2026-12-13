package com.ai.assistance.operit.core.companion.games

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BoardRulesTest {
    private fun JSONObject.play(vararg moves: String) {
        for (move in moves) BoardRules.play(this, getInt("turn"), move)
    }

    private fun JSONObject.reject(move: String) {
        val before = toString()
        assertThrows(IllegalArgumentException::class.java) { play(move) }
        assertEquals(before, toString())
    }

    private fun JSONObject.piece(square: String): Char {
        val board = BoardPosition(this)
        return board.cells[board.point(square)]
    }

    private fun position(kind: String, vararg pieces: Pair<String, Char>): JSONObject {
        val state = BoardRules.create(kind, 0)
        val board = BoardPosition(state)
        for (i in board.cells.indices) if (board.cells[i] != '#') board.cells[i] = '.'
        for ((square, piece) in pieces) board.cells[board.point(square)] = piece
        val encoded = board.cells.concatToString()
        if (kind == "go") state.put("positions", JSONObject().put(encoded, true))
        if (kind == "chess") state.put("rights", "")
        return state.put("board", encoded)
    }

    @Test fun bothSeatsSeeTheSameCoordinatesAndEveryListedOpeningMoveCanBePlayed() {
        for (kind in listOf("reversi", "chess", "xiangqi", "jungle", "halma")) {
            val initial = BoardRules.create(kind, 1)
            val view = BoardRules.view(initial, 1)
            val other = BoardRules.view(initial, 0)
            assertEquals(view.getJSONArray("grid").toString(), other.getJSONArray("grid").toString())
            assertFalse(other.has("legal"))
            val legal = view.getJSONArray("legal")
            assertTrue(legal.length() > 0)
            if (kind == "chess") assertEquals(20, legal.length())
            if (kind == "xiangqi") assertEquals(44, legal.length())
            assertThrows(IllegalArgumentException::class.java) { BoardRules.play(initial, 0, legal.getString(0)) }
            for (i in 0 until legal.length()) {
                val restored = JSONObject(initial.toString())
                restored.play(legal.getString(i))
                assertEquals(0, restored.getInt("turn"))
            }
        }
    }

    @Test fun gomokuRecognizesDiagonalAndWillNotAcceptLateMoves() {
        val state = BoardRules.create("gomoku", 1)
        state.play("A1")
        state.reject("A1")
        state.reject("P1")
        state.play("C1", "B2", "D1", "C3", "E1", "D4", "F1", "E5")
        assertEquals(1, state.getInt("winner"))
        state.reject("G1")
    }

    @Test fun goRemovesCapturedGroupsAndPassesScoreTheCurrentBoard() {
        val state = BoardRules.create("go", 0)
        state.play("B1", "A1", "A2")
        assertEquals('.', state.piece("A1"))
        state.reject("A1")
        state.play("停一手", "停一手")
        assertEquals(0, state.getInt("winner"))
    }

    @Test fun koCannotBeRecapturedEvenAfterReloading() {
        val state = position("go", "B1" to 'x', "C1" to 'X', "A2" to 'x', "B2" to 'X')
        state.play("A1")
        assertEquals('.', state.piece("B1"))
        JSONObject(state.toString()).reject("B1")
    }

    @Test fun reversiRequiresABracketAndEndsWhenNeitherSideCanFlip() {
        val state = BoardRules.create("reversi", 0)
        state.reject("A1")
        state.play("D3")
        assertEquals('X', state.piece("D4"))
        val last = position("reversi", "A1" to 'X', "B1" to 'x')
        last.play("C1")
        assertEquals(0, last.getInt("winner"))
    }

    @Test fun xiangqiScreensBlockHorsesAndPreventTheGeneralsFromFacingEachOther() {
        val state = BoardRules.create("xiangqi", 0)
        state.reject("B3-B8")
        state.play("B3-B10")
        assertEquals('C', state.piece("B10"))
        val facing = position("xiangqi", "E1" to 'K', "E10" to 'k', "E5" to 'R')
        facing.reject("E5-D5")
        val horse = position("xiangqi", "E1" to 'K', "D10" to 'k', "B1" to 'N', "B2" to 'P')
        horse.reject("B1-C3")
    }

    @Test fun checkmateCastlingAndEnPassant() {
        val mate = BoardRules.create("chess", 0)
        mate.play("F2-F3", "E7-E5", "G2-G4", "D8-H4")
        assertEquals(1, mate.getInt("winner"))
        val castle = BoardRules.create("chess", 0)
        castle.play("E2-E4", "E7-E5", "G1-F3", "B8-C6", "F1-E2", "G8-F6", "E1-G1")
        assertEquals('K', castle.piece("G1"))
        assertEquals('R', castle.piece("F1"))
        assertEquals('.', castle.piece("H1"))
        val ep = BoardRules.create("chess", 1)
        ep.play("E2-E4", "A7-A6", "E4-E5", "D7-D5", "E5-D6")
        assertEquals('.', ep.piece("D5"))
        assertEquals('P', ep.piece("D6"))
    }

    @Test fun underpromotionAndRepetitionAreExplicitDraws() {
        val state = position("chess", "E1" to 'K', "E8" to 'k', "A7" to 'P')
        state.play("A7-A8=N")
        assertEquals('N', state.piece("A8"))
        assertEquals(-1, state.getInt("winner"))
        val repetition = BoardRules.create("chess", 0)
        repeat(2) { repetition.play("G1-F3", "G8-F6", "F3-G1", "F6-G8") }
        assertEquals(-1, repetition.getInt("winner"))
    }

    @Test fun starBoardHas121HolesAndJumpPathsNeverIncludeASingleStep() {
        val opening = BoardRules.create("halma", 0)
        assertEquals(121, opening.getString("board").count { it != '#' })
        opening.play("F3-E5")
        val state = position("halma", "A5" to 'X', "B5" to 'x', "D5" to 'X')
        state.reject("A5-F5")
        state.play("A5-E5")
        assertEquals('X', state.piece("E5"))
    }

    @Test fun jungleRespectsWaterTrapsAndDens() {
        position("jungle", "A4" to 'L', "C4" to 'r').reject("A4-D4")
        val clear = position("jungle", "A4" to 'L', "D4" to 'd')
        clear.play("A4-D4")
        assertEquals('L', clear.piece("D4"))
        position("jungle", "C4" to 'R', "D4" to 'e').reject("C4-D4")
        position("jungle", "C2" to 'C', "D2" to 'e').play("C2-D2")
        val den = position("jungle", "D8" to 'R', "A1" to 'c')
        den.play("D8-D9")
        assertEquals(0, den.getInt("winner"))
    }
}
