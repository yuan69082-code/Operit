package com.ai.assistance.operit.core.companion.games

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GameSubjectProtocolTest {
    private fun view(trigger: String) = JSONObject().put("status", "playing").put("trigger", trigger)

    @Test fun silenceOrACommentCanRescheduleButNeverPlayTheOtherSeat() {
        val input = view("idle")
        assertEquals("none", GameSubjectProtocol.parse("{}", input).getString("action"))
        val reply = GameSubjectProtocol.parse("""{"say":"在想哪一步？","minutes":7}""", input)
        assertEquals("none", reply.getString("action"))
        assertEquals(7, reply.getInt("minutes"))
        assertEquals("在想哪一步？", reply.getString("say"))
        for (bad in listOf("""{"action":"move","value":"A2"}""", """{"minutes":0}""",
                """{"minutes":181}""", """{"minutes":1.5}""", """{"minutes":"3"}""")) {
            assertThrows(IllegalArgumentException::class.java) { GameSubjectProtocol.parse(bad, input) }
        }
    }

    @Test fun actionAndSpeechAreOneDecisionAndNoPrivateReasoningIsReturned() {
        val decision = """<think>private</think>{"action":"move","value":"A4-B5","say":"轮到你了。"}"""
        val reply = GameSubjectProtocol.parse(decision, view("turn"))
        assertEquals("A4-B5", reply.getString("value"))
        assertEquals("轮到你了。", reply.getString("say"))
        assertFalse(reply.toString().contains("private"))
        for (bad in listOf("""{"action":"move"}""", """{}{}""", """{"otherHand":["J"]}""",
                """{"action":"invoke_tool","value":"send"}""", """{"say":true}""")) {
            assertThrows(IllegalArgumentException::class.java) { GameSubjectProtocol.parse(bad, view("turn")) }
        }
    }

    @Test fun invitationAndOffersNeedAnExplicitDecisionAndOnlyOneLookupIsAllowed() {
        val input = view("invite").put("status", "invited")
        assertThrows(IllegalArgumentException::class.java) { GameSubjectProtocol.parse("{}", input) }
        assertEquals("decline", GameSubjectProtocol.parse("""{"action":"decline"}""", input).getString("action"))
        val draw = view("undo").put("drawBy", 0)
        assertThrows(IllegalArgumentException::class.java) { GameSubjectProtocol.parse("""{"action":"approve"}""", draw) }
        assertEquals("agreeDraw", GameSubjectProtocol.parse("""{"action":"agreeDraw"}""", draw).getString("action"))
        val query = """{"action":"lookup","value":"#32"}"""
        assertEquals("#32", GameSubjectProtocol.parse(query, view("say")).getString("value"))
        assertThrows(IllegalArgumentException::class.java) { GameSubjectProtocol.parse(query, view("lookup")) }
    }

    @Test fun longHistoryLeavesTheLatestTextAndBoardWithoutEditingTheArchive() {
        val records = org.json.JSONArray()
        repeat(40) { records.put(JSONObject().put("seq", it).put("text", "旧".repeat(1200))) }
        val raw = view("turn").put("scene", JSONObject().put("text", "棋盘")).put("events", records)
        val input = GameSubjectProtocol.observation(raw)
        assertTrue(input.length <= 32_768)
        val limited = JSONObject(input)
        val visible = limited.getJSONArray("events")
        assertEquals(39, visible.getJSONObject(visible.length() - 1).getInt("seq"))
        assertEquals("棋盘", limited.getJSONObject("scene").getString("text"))
        assertEquals(40, records.length())
        assertFalse(raw.has("historyLimited"))
    }

    @Test fun unprojectedSavedPositionIsNeverAModelInput() {
        assertThrows(IllegalArgumentException::class.java) {
            GameSubjectProtocol.observation(view("turn").put("position", JSONObject().put("deck", "secret")))
        }
    }
}
