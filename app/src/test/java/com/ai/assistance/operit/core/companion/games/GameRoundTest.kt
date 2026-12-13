package com.ai.assistance.operit.core.companion.games

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class GameRoundTest {
    private class Match {
        var current = GameRound.empty()
        val packets = JSONArray()
        var now = 1_800_000_000_000L
        fun send(actor: Int, action: String, value: String = "", say: String = "", minutes: Int? = null): JSONObject {
            val prior = current.toString()
            val packet = try {
                GameRound.transition(current, actor, action, value, say, minutes, now) { seq ->
                    packets.getJSONObject(seq.toInt() - 1).getJSONObject("state")
                }
            } finally {
                assertEquals("a transition must never mutate a saved snapshot", prior, current.toString())
            }
            packets.put(packet)
            current = packet.getJSONObject("state")
            assertEquals(packets.length(), current.getInt("revision"))
            val event = packet.getJSONObject("event")
            assertEquals(current.getInt("revision"), event.getInt("seq"))
            assertEquals(current.getInt("step"), event.getInt("step"))
            return event
        }

        fun start(kind: String = "gomoku") {
            send(0, "invite", "$kind:0")
            send(1, "accept")
        }

        fun due(at: Long = now) = GameRound.due(current, at)
        fun canAct(seat: Int) = GameRound.view(current, seat, JSONArray()).getBoolean("canAct")
    }

    @Test fun onlyInviteeCanAcceptOrDeclineAndOnlyInviterCanCancel() {
        val match = Match()
        match.send(0, "invite", "gomoku:0")
        assertEquals("invite", match.due())
        assertThrows(IllegalArgumentException::class.java) { match.send(0, "accept") }
        assertThrows(IllegalArgumentException::class.java) { match.send(1, "cancel") }
        match.send(1, "decline")
        assertEquals("ended", match.current.getString("status"))
        assertFalse(match.current.has("position"))
        assertThrows(IllegalArgumentException::class.java) { match.send(0, "again") }
        match.send(1, "invite", "go:1")
        assertEquals("", match.due())
        match.send(1, "cancel")
        match.send(1, "invite", "xiangqi:1")
        match.send(0, "accept")
        assertEquals("turn", match.due())
        assertTrue(match.canAct(1))
        assertFalse(match.canAct(0))
    }

    @Test fun aMoveCanIncludeSpeechAndEitherSeatCanChatWithoutTakingATurn() {
        val match = Match()
        match.start()
        assertThrows(IllegalArgumentException::class.java) { match.send(1, "move", "D3") }
        val event = match.send(0, "move", "D3", "轮到你了")
        assertTrue(event.getString("text").contains("D3"))
        assertTrue(event.getString("text").contains("轮到你了"))
        assertEquals("turn", match.due())
        assertThrows(IllegalArgumentException::class.java) { match.send(0, "move", "A1") }
        val beforeChat = match.current.getJSONObject("position").toString()
        match.send(0, "say", "要想多久？")
        assertEquals("say", match.due())
        match.send(1, "say", "快好了")
        assertEquals(beforeChat, match.current.getJSONObject("position").toString())
        assertEquals(1, match.current.getInt("step"))
        assertTrue(match.canAct(1))
        match.send(1, "move", "E4")
        assertTrue(match.canAct(0))
    }

    @Test fun pauseBlocksLateMovesAndWakesUntilResumeThenRematchFlipsFirstSeat() {
        val match = Match()
        match.start()
        val firstId = match.current.getString("id")
        match.send(0, "move", "D3")
        match.send(0, "pause")
        assertEquals("", match.due(Long.MAX_VALUE))
        assertFalse(match.canAct(1))
        assertThrows(IllegalArgumentException::class.java) { match.send(1, "move", "E4") }
        match.send(1, "say", "等你回来")
        assertEquals("", match.due(Long.MAX_VALUE))
        match.send(0, "resume")
        assertEquals("turn", match.due())
        match.send(1, "move", "E4")
        match.send(0, "resign")
        assertTrue(match.current.getString("result").contains("助手胜"))
        assertEquals("result", match.due())
        match.send(1, "again")
        assertNotEquals(firstId, match.current.getString("id"))
        assertEquals("invited", match.current.getString("status"))
        assertFalse(match.current.has("position"))
        match.send(0, "accept")
        assertTrue(match.canAct(1))
        assertEquals(0, match.current.getInt("step"))
    }

    @Test fun undoReplaysPreMoveSnapshotOnlyAfterConsentAndDoesNotEraseTheConversation() {
        val match = Match()
        match.start()
        match.send(0, "move", "D3")
        val oneMove = match.current.getJSONObject("position").toString()
        match.send(1, "move", "E4")
        match.send(1, "say", "我下在旁边")
        match.send(1, "undo")
        assertThrows(IllegalArgumentException::class.java) { match.send(1, "approve") }
        assertThrows(IllegalArgumentException::class.java) { match.send(0, "move", "F5") }
        match.send(0, "reject")
        assertEquals(2, match.current.getInt("step"))
        match.send(0, "undo")
        assertEquals("undo", match.due())
        match.send(1, "approve")
        assertEquals(1, match.current.getInt("step"))
        assertEquals(oneMove, match.current.getJSONObject("position").toString())
        assertTrue(match.canAct(1))
        assertEquals("我下在旁边", match.packets.getJSONObject(4).getJSONObject("event").getString("text"))
        match.send(1, "draw")
        assertThrows(IllegalArgumentException::class.java) { match.send(1, "agreeDraw") }
        match.send(0, "denyDraw")
        assertTrue(match.canAct(1))
        match.send(0, "draw")
        match.send(1, "agreeDraw")
        assertEquals("ended", match.current.getString("status"))
        assertTrue(match.current.getString("result").contains("和局"))
    }

    @Test fun quietCheckStartsANewIntervalAndBothParticipantsCanAdjustIt() {
        val match = Match()
        match.start()
        assertEquals(3, match.current.getInt("minutes"))
        assertEquals("", match.due(match.now + 179_999L))
        match.now += 180_000L
        assertEquals("idle", match.due())
        match.send(1, "none")
        assertEquals("", match.due(match.now + 179_999L))
        assertEquals("idle", match.due(match.now + 180_000L))
        match.send(0, "minutes", minutes = 7)
        assertEquals("", match.due(match.now + 419_999L))
        assertEquals("idle", match.due(match.now + 420_000L))
        match.send(1, "none", minutes = 1)
        assertEquals("", match.due(match.now + 59_999L))
        assertEquals("idle", match.due(match.now + 60_000L))
        assertThrows(IllegalArgumentException::class.java) { match.send(0, "minutes", minutes = 0) }
        assertThrows(IllegalArgumentException::class.java) { match.send(1, "minutes", minutes = 181) }
        match.send(0, "move", "D3")
        match.send(0, "minutes", minutes = 4)
        assertEquals("turn", match.due())
        match.send(1, "none")
        assertEquals("", match.due(match.now + 239_999L))
        assertEquals("turn", match.due(match.now + 240_000L))
    }

    @Test fun archiveAndReplayNeverLeakASecretThroughAnotherSeatOrAFutureEvent() {
        val ledger = GameLedger.get(RuntimeEnvironment.getApplication())
        val match = Match()
        val secret = "纸鹤藏在第二扇窗"
        match.start("soup")
        match.send(0, "move", "自拟 海边｜$secret")
        val cutoff = match.current.getLong("revision")
        match.send(1, "say", "未来的消息")
        val id = match.current.getString("id")
        val scope = "test-$id"
        ledger.append(scope, match.packets)
        fun rows(seat: Int, query: String, through: Long = Long.MAX_VALUE) =
            ledger.records(scope, id, seat, 0, query, through).getJSONArray("rows")
        assertEquals(1, rows(0, secret).length())
        assertEquals(0, rows(1, secret).length())
        assertFalse(rows(1, "#1").toString().contains(secret))
        assertEquals(0, rows(1, "未来", cutoff).length())
        assertEquals(1, rows(1, "未来").length())
        assertEquals(0, ledger.records("other-$scope", id, 0, 0, "").getJSONArray("rows").length())
        val snapshot = ledger.snapshot(scope, cutoff)
        val host = GameRound.view(snapshot, 0, rows(0, "", cutoff))
        val guesser = GameRound.view(snapshot, 1, rows(1, "", cutoff))
        assertTrue(host.toString().contains(secret))
        assertFalse(GameRound.publicView(snapshot).toString().contains(secret))
        assertFalse(rows(-1, "", cutoff).toString().contains(secret))
        assertEquals(0, rows(-1, secret, cutoff).length())
        assertFalse(guesser.toString().contains(secret))
        assertFalse(guesser.toString().contains("未来的消息"))
        assertFalse(guesser.getJSONArray("events").getJSONObject(0).has("command"))
        assertEquals(1, ledger.archives(scope, 0).getJSONArray("rows").length())
    }
}
