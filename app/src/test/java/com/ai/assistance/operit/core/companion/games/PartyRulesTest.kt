package com.ai.assistance.operit.core.companion.games

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PartyRulesTest {
    private fun fresh(kind: String, seat: Int = 0) = PartyRules.create(kind, seat)
    private fun step(s: JSONObject, move: String): String {
        val actor = s.getInt("turn")
        val prior = JSONObject(s.toString())
        PartyRules.play(s, actor, move)
        return PartyRules.describe(prior, actor, move, s)
    }
    private fun see(s: JSONObject, seat: Int) = PartyRules.view(JSONObject(s.toString()), seat)
    private fun text(s: JSONObject, seat: Int) = see(s, seat).getString("text")
    private fun choices(s: JSONObject) = see(s, s.getInt("turn")).getJSONArray("moves").partyRows()

    @Test fun eitherPlayerCanHostAndOnlyTheHostKnowsTheSecret() {
        for (kind in listOf("soup", "who", "questions", "words")) for (host in 0..1) {
            val s = fresh(kind, host)
            assertFalse(step(s, "自拟 海边｜暗号七十三").contains("暗号七十三"))
            assertTrue(text(s, host).contains("暗号七十三"))
            assertFalse(see(s, 1 - host).toString().contains("暗号七十三"))
            if (kind == "words") step(s, "提示 带有数字")
            else {
                step(s, "问 有数字吗")
                assertThrows(IllegalArgumentException::class.java) { step(s, "猜对了") }
                step(s, "是")
            }
            step(s, "猜 一种秘密口令")
            assertFalse(s.has("winner"))
            step(s, "猜对了")
            assertEquals(1 - host, s.getInt("winner"))
            assertTrue(text(s, 1 - host).contains("暗号七十三"))
        }
    }

    @Test fun exactlyTwentyQuestionsAndBoundedCurrentNotes() {
        val s = fresh("questions", 1)
        step(s, "抽题")
        repeat(20) {
            assertFalse(s.has("winner"))
            step(s, "问 第 ${it + 1} 个问题")
            step(s, "否")
        }
        assertEquals(1, s.getInt("winner"))
        assertFalse(text(s, 0).contains("第 1 个问题"))
        assertThrows(IllegalArgumentException::class.java) { step(s, "问 再问一次") }
    }

    @Test fun codesArePrivateAndFeedbackIsExact() {
        val s = fresh("bulls")
        assertThrows(IllegalArgumentException::class.java) { step(s, "0000") }
        assertFalse(step(s, "0987").contains("0987"))
        assertFalse(text(s, 1).contains("0987"))
        step(s, "1234")
        assertTrue(step(s, "1243").contains("2A2B"))
        step(s, "0987")
        assertEquals(1, s.getInt("winner"))
    }

    @Test fun hiddenChoiceIsRevealedOnlyAfterBothVotes() {
        for (kind in listOf("sync", "know")) {
            val s = fresh(kind)
            repeat(6) { r ->
                assertEquals(r % 2, s.getInt("turn"))
                val choice = choices(s).first()
                assertFalse(step(s, choice).contains(choice))
                assertFalse(text(s, 1 - r % 2).contains("你锁定了"))
                assertTrue(step(s, choice).contains(choice))
            }
            assertEquals(if (kind == "know") -1 else 2, s.getInt("winner"))
        }
    }

    @Test fun threeInARowAndTwoBoxesWithOneLine() {
        val x = fresh("tictactoe", 1)
        step(x, "A1")
        assertThrows(IllegalArgumentException::class.java) { step(x, "A1") }
        listOf("A2", "B2", "C2", "C3").forEach { step(x, it) }
        assertEquals(1, x.getInt("winner"))
        val dots = fresh("dots")
        listOf("A2", "B1", "B3", "D1", "D3", "E2", "C2").forEach { step(dots, it) }
        assertEquals(2, dots.getJSONArray("score").getInt(0))
        assertEquals(0, dots.getInt("turn"))
    }

    @Test fun aWholeDrawingTakesOneMoveAndTheGuessingSeatCannotSeeTheWord() {
        val s = fresh("draw", 1).put("secret", "星光小船")
        assertTrue(see(s, 1).getBoolean("paint"))
        assertThrows(IllegalArgumentException::class.java) { step(s, "画 A1-T21") }
        assertEquals("0".repeat(400), s.getString("ink"))
        val description = step(s, "画 A1-T20 A20-T1")
        assertFalse(description.contains("星光小船"))
        assertEquals(40, see(s, 0).getString("ink").count { it == '1' })
        assertFalse(see(s, 0).toString().contains("星光小船"))
        step(s, "猜 灯塔")
        step(s, "重画 A1-T1")
        assertEquals(20, see(s, 0).getString("ink").count { it == '1' })
        step(s, "猜 星光小船")
        assertEquals(2, s.getInt("winner"))
        val human = fresh("draw")
        val bitmap = "1".repeat(20) + "0".repeat(380)
        step(human, "画 $bitmap")
        assertEquals(bitmap, see(human, 1).getString("ink"))
    }

    @Test fun cardsStayConcealedUntilRevealedAndPairsGrantAnotherTurn() {
        val s = fresh("match")
        val tiles = s.getJSONArray("tiles").partyRows()
        assertFalse(see(s, 1).toString().contains(tiles.first()))
        fun pos(i: Int) = ('A' + (i % 4)).toString() + (i / 4 + 1)
        step(s, "A1")
        assertThrows(IllegalArgumentException::class.java) { step(s, "A1") }
        step(s, pos(tiles.lastIndexOf(tiles.first())))
        assertEquals(0, s.getInt("turn"))
        assertEquals(1, s.getJSONArray("score").getInt(0))
    }

    @Test fun runwayCollisionAndExactLanding() {
        val s = fresh("flight")
        val planes = s.getJSONArray("planes")
        planes.put(0, 0).put(1, 24).put(2, 15)
        s.put("die", 3)
        step(s, "飞1")
        assertEquals(-1, planes.getInt(2))
        s.put("turn", 0).put("die", 2)
        planes.put(0, 22)
        step(s, "飞1")
        assertEquals(0, s.getInt("winner"))
    }

    @Test fun exchangeOnlyTheOtherRoomsMapThenCombineTwoSignalStrips() {
        val s = fresh("escape")
        val rooms = s.getJSONArray("rooms")
        rooms.getJSONObject(0).put("key", "012345").put("signal", "831")
        rooms.getJSONObject(1).put("key", "654321").put("signal", "259")
        for (i in 0..1) rooms.getJSONObject(i).put("order", org.json.JSONArray(listOf("船","星","雨","灯")))
        assertFalse(text(s, 0).contains("船=6"))
        assertFalse(text(s, 1).contains("船=0"))
        step(s, "6543")
        step(s, "0000")
        assertEquals(1, s.getInt("turn"))
        step(s, "0123")
        assertTrue(text(s, 0).contains("831"))
        assertFalse(text(s, 0).contains("259"))
        step(s, "080")
        assertEquals(2, s.getInt("winner"))
    }

    @Test fun secretVotesAndBranchingEndings() {
        for (kind in listOf("case", "mystery")) {
            val s = fresh(kind)
            listOf("调查", "调查", "证词 我找到了线索", "证词 我也找到了").forEach { step(s, it) }
            val answer = choices(s).first()
            assertFalse(step(s, answer).contains(answer))
            assertFalse(text(s, 1).contains("你已提交"))
            step(s, choices(s).last())
            assertEquals(3, s.getInt("winner"))
        }
        val s = fresh("adventure")
        listOf("沿缆绳上岸", "带走磁带", "倒放录音", "跟随闪光离岛").forEach { step(s, it) }
        assertEquals(2, s.getInt("winner"))
    }

    @Test fun skipIsAllowedAndIdiomContinuationCanBeChallenged() {
        val t = fresh("truth")
        repeat(6) {
            step(t, "真心话")
            step(t, "抽题")
            step(t, "跳过")
        }
        assertEquals(2, t.getInt("winner"))
        val i = fresh("idiom")
        step(i, "海阔天空")
        assertThrows(IllegalArgumentException::class.java) { step(i, "一心一意") }
        step(i, "空前绝后")
        step(i, "请换一个")
        assertEquals(1, i.getInt("turn"))
        step(i, "空穴来风")
    }
}
