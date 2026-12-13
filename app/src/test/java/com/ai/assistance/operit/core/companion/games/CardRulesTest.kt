package com.ai.assistance.operit.core.companion.games

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CardRulesTest {
    private fun table(kind: String, mine: List<Int>, theirs: List<Int>) =
        CardRules.create(kind, 0).apply {
            remove("winner")
            setCardHand(0, mine)
            setCardHand(1, theirs)
        }

    private fun options(s: JSONObject, seat: Int): List<String> {
        val moves = CardRules.view(s, seat).getJSONArray("moves")
        return List(moves.length()) { moves.getString(it) }
    }

    private fun act(s: JSONObject, seat: Int, move: String): String {
        val before = JSONObject(s.toString())
        CardRules.play(s, seat, move)
        return CardRules.describe(before, seat, move, s)
    }

    @Test fun mahjongDealRetainsEveryTileButOnlyProjectsTheViewersHand() {
        val s = CardRules.create("mahjong", 1)
        val all = s.cardHand(0) + s.cardHand(1) + s.getJSONArray("wall").cardValues()
        assertEquals(List(108) { it / 4 }, all.sorted())
        assertEquals(14, s.cardHand(1).size)
        val view = CardRules.view(s, 0)
        assertEquals(13, view.getJSONArray("hand").length())
        assertFalse(view.has("hands"))
        assertFalse(view.has("wall"))
        assertTrue(options(s, 0).isEmpty())
        assertTrue("打 {牌}" in options(s, 1))
        assertThrows(IllegalArgumentException::class.java) { act(s, 0, "打 1") }
    }

    @Test fun winChecksPairSequencesSevenPairsAndSuitBoundaries() {
        assertTrue(CardMahjong.wins(listOf(0, 0, 0, 1, 2, 3, 9, 10, 11, 12, 13, 14, 24, 24), 0))
        assertTrue(CardMahjong.wins(listOf(1, 1, 5, 5, 9, 9, 15, 15, 18, 18, 20, 20, 23, 23), 0))
        assertFalse(CardMahjong.wins(listOf(7, 8, 9, 23, 23), 3))
        assertTrue(CardMahjong.wins(listOf(7, 7), 4))
        assertFalse(CardMahjong.wins(listOf(0, 0, 0, 0, 0), 3))
    }

    @Test fun takingADiscardConsumesOnlyTheChosenTilesAndDoesNotDrawTwice() {
        val s = table("mahjong", listOf(2, 6), listOf(0, 1, 2, 2, 3, 4, 9))
        act(s, 0, "打 1")
        assertTrue(options(s, 1).containsAll(listOf("吃 1万2万3万", "吃 2万3万4万", "吃 3万4万5万", "碰", "摸")))
        val remaining = s.getJSONArray("wall").length()
        act(s, 1, "吃 2万3万4万")
        assertEquals(listOf(0, 2, 2, 4, 9), s.cardHand(1))
        assertEquals(1, s.getInt("turn"))
        assertEquals(0, s.getJSONArray("river").getJSONArray(0).length())
        assertEquals(remaining, s.getJSONArray("wall").length())
        assertEquals(listOf("打 {牌}"), options(s, 1))
    }

    @Test fun openAndConcealedKongsTakeOneReplacementWithoutRevealingHiddenTiles() {
        val open = table("mahjong", listOf(4, 8), listOf(4, 4, 4, 9))
            .put("wall", JSONArray(listOf(0, 26)))
        act(open, 0, "打 1")
        assertTrue("杠" in options(open, 1))
        act(open, 1, "杠")
        assertEquals(listOf(9, 26), open.cardHand(1))
        assertEquals(1, open.getJSONArray("wall").length())

        val closed = table("mahjong", listOf(4, 4, 4, 4, 8), listOf(9, 12))
            .put("drawn", 4).put("wall", JSONArray(listOf(2, 26)))
        val text = act(closed, 0, "暗杠 5万")
        assertEquals("暗杠并补牌", text)
        val opponent = CardRules.view(closed, 1).toString()
        assertTrue(opponent.contains("暗杠"))
        assertFalse(opponent.contains("5万"))
        assertFalse(opponent.contains("9条"))
        assertEquals(listOf(8, 26), closed.cardHand(0))
    }

    @Test fun finalDiscardCanWinOrDrawWithoutTakingAReplacement() {
        val s = table("mahjong", listOf(24), listOf(0, 0, 0, 1, 2, 3, 9, 10, 11, 12, 13, 14, 24))
            .put("wall", JSONArray())
        act(s, 0, "打 1")
        assertEquals(listOf("胡", "过"), options(s, 1))
        val draw = JSONObject(s.toString())
        act(draw, 1, "过")
        assertEquals(-1, draw.getInt("winner"))
        act(s, 1, "胡")
        assertEquals(1, s.getInt("winner"))
    }

    @Test fun addedKongUpgradesThePungWithoutAddingAMeldOrExposingTheReplacement() {
        val s = table("mahjong", listOf(4, 9), listOf(0, 4, 4, 8))
            .put("wall", JSONArray(listOf(26, 4, 16)))
        act(s, 0, "打 1")
        act(s, 1, "碰")
        act(s, 1, "打 1") // seat zero automatically draws 16
        act(s, 0, "打 1") // seat one automatically draws the fourth 5万
        assertTrue("补杠 5万" in options(s, 1))
        val message = act(s, 1, "补杠 5万")
        assertFalse(message.contains("9条"))
        assertEquals(listOf(8, 26), s.cardHand(1))
        assertEquals(1, s.getJSONArray("melds").getJSONArray(1).length())
    }

    @Test fun landlordBiddingProtectsTheBottomUntilWonAndDoesNotAddAThirdPlayer() {
        val s = CardRules.create("landlord", 0)
        val bottom = s.getJSONArray("bottom").cardValues()
        assertEquals(37, (s.cardHand(0) + s.cardHand(1) + bottom).distinct().size)
        act(s, 0, "叫 2")
        assertFalse(CardRules.view(s, 1).has("bottom"))
        assertEquals(listOf("不叫", "叫 3"), options(s, 1))
        assertThrows(IllegalArgumentException::class.java) { act(s, 1, "叫 1") }
        act(s, 1, "不叫")
        assertTrue(s.cardHand(0).containsAll(bottom))
        assertEquals(20, s.cardHand(0).size)
        assertEquals(17, s.cardHand(1).size)
        assertEquals(0, s.getInt("turn"))
    }

    @Test fun runFastRequiresBeatingPairsAndPassingWhenBlocked() {
        val s = table("runfast", listOf(0, 1, 48), listOf(4, 5, 8))
        act(s, 0, "出 1,2")
        assertThrows(IllegalArgumentException::class.java) { act(s, 1, "过") }
        assertThrows(IllegalArgumentException::class.java) { act(s, 1, "出 1,1") }
        assertEquals(3, s.cardHand(1).size)
        act(s, 1, "出 1,2")
        assertEquals(listOf("过"), options(s, 0))
        act(s, 0, "过")
        act(s, 1, "出 1")
        assertEquals(1, s.getInt("winner"))
    }

    @Test fun climbCanPassEvenWithALegalCounterAndOldMaidFinishesOnMatching() {
        val s = table("climb", listOf(0, 1), listOf(4, 5))
        assertThrows(IllegalArgumentException::class.java) { act(s, 0, "过") }
        act(s, 0, "出 1")
        act(s, 1, "过")
        act(s, 0, "出 1")
        assertEquals(0, s.getInt("winner"))
        val old = table("oldmaid", listOf(0), listOf(1, 52))
        act(old, 0, "抽 1")
        assertEquals(0, old.getInt("winner"))
        assertEquals(listOf(52), old.cardHand(1))
    }

    @Test fun bluffHidesSelectedCardsUntilChallengedAndEmptyHandIsNotInstantVictory() {
        val deal = CardRules.create("bluff", 0)
        assertEquals(26, (deal.cardHand(0) + deal.cardHand(1)).distinct().size)
        val s = table("bluff", listOf(0, 1), listOf(8, 9))
        val announcement = act(s, 0, "报 A 1,2")
        assertFalse(s.has("winner"))
        assertFalse(announcement.contains("♠3"))
        assertFalse(announcement.contains("1,2"))
        assertFalse(CardRules.view(s, 1).toString().contains("♠3"))
        assertEquals(listOf("质疑", "认可"), options(s, 1))
        val accepted = JSONObject(s.toString())
        act(accepted, 1, "认可")
        assertEquals(0, accepted.getInt("winner"))
        assertTrue(act(s, 1, "质疑").contains("♠3"))
        assertEquals(listOf(0, 1), s.cardHand(0))
        assertEquals(1, s.getInt("turn"))
        assertFalse(s.has("winner"))
    }
}
