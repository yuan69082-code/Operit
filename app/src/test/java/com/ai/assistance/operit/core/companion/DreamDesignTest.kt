package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.util.ChatMarkupRegex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class DreamDesignTest {
    @Test fun protocolItemsNeverCountAsDreamTextOrTurnIntoCheckpoints() {
        val meta = ChatMarkupRegex.openAiResponsesReasoningMetaTag("A".repeat(20000))
        val json = """{"actor":"subject","outcome":"continue","text":"看见一扇门"}"""
        for (split in listOf(2000, meta.length - 5, meta.length - 1, meta.length)) {
            assertEquals("", ChatMarkupRegex.structuredReply(meta.take(split)))
        }
        val reply = ChatMarkupRegex.structuredReply(meta + "\n<think>隐藏</think>" + json +
            ChatMarkupRegex.geminiThoughtSignatureMetaTag("e30="))
        assertEquals(json, reply)
        assertEquals("看见一扇门", DreamResponse.parse(reply, "subject").text)
        assertThrows(DreamResponse.Invalid::class.java) { DreamResponse.parse(reply, "environment") }
        val unknown = """<meta provider="other">abc</meta>"""
        assertEquals(unknown, ChatMarkupRegex.structuredReply(unknown))
    }

    @Test fun drawsCoverThemesAndBothBasesWithoutFollowingTheOldChosenTheme() {
        val found = mutableSetOf<String>()
        val bases = mutableSetOf<String>()
        repeat(200) { seed ->
            val result = DreamDesign.draw(JSONObject().put("theme_mode", "single").put("theme", "forced"), Random(seed))
            assertEquals(1, result.getJSONArray("themes").length())
            found += result.getJSONArray("themes").getString(0)
            bases += result.getString("basis")
        }
        assertEquals(DreamDesign.themes.toSet(), found)
        assertTrue("春梦" in found && "冒险" in found)
        assertEquals(setOf("materials", "inner_state"), bases)
    }
    @Test fun multipleThemesAreUniqueAndAreNotATimeline() {
        val result = DreamDesign.draw(JSONObject().put("theme_mode", "multiple").put("theme_count", 4), Random(17))
        val themes = result.getJSONArray("themes")
        assertEquals(4, themes.length())
        assertEquals(4, (0 until themes.length()).map { themes.getString(it) }.toSet().size)
        assertTrue(result.getBoolean("not_a_sequence"))
        assertTrue(result.getBoolean("may_change_during_dream"))
    }
    @Test fun randomShortAndLongDreamsCoverTheirOwnInclusiveRanges() {
        val lengths = mutableSetOf<Int>()
        val paces = mutableSetOf<String>()
        repeat(500) { seed ->
            val d = DreamDesign.draw(JSONObject().put("steps", 6).put("theme_mode", "multiple"), Random(seed))
            lengths += d.getInt("interactions")
            for (i in 0 until d.getInt("interactions")) paces += DreamDesign.pace(d, i)
            val range = if (d.getString("rhythm") == "short") 3..5 else 5..10
            assertTrue(d.getInt("interactions") in range)
            assertTrue(d.getString("rhythm") in setOf("short", "long"))
            assertTrue(d.getBoolean("not_a_sequence"))
        }
        assertEquals((3..10).toSet(), lengths)
        assertEquals(setOf("linger", "flow", "jump"), paces)
    }
    @Test fun intensityIsDrawnWithLengthAndLegacySmallBudgetsStillAllowThreeTurns() {
        val degrees = mutableSetOf<String>()
        repeat(150) { seed ->
            for (steps in 1..6) {
                val draw = DreamDesign.draw(JSONObject().put("steps", steps), Random(seed))
                assertTrue(draw.getInt("interactions") in 3..10)
                degrees += draw.getString("intensity")
            }
        }
        assertEquals(setOf("normal", "heavy"), degrees)
    }
    @Test fun aConfiguredLongMainDreamKeepsItsMaterialAndLengthWithInterludesOnlyInTheMiddle() {
        val anchor = JSONObject().put("material", "雨夜的旧书店，书页有木头的气味。")
            .put("theme", "日常").put("intensity", "heavy").put("rhythm", "long")
        val original = anchor.toString()
        repeat(30) { seed ->
            val draw = DreamDesign.draw(JSONObject().put("steps", 1).put("theme_mode", "multiple").put("theme_count", 4), Random(seed), anchor)
            assertEquals(6, draw.getInt("interactions"))
            assertEquals("long", draw.getString("rhythm"))
            assertEquals("heavy", draw.getString("intensity"))
            assertEquals(original, draw.getJSONObject("anchor").toString())
            assertEquals("日常", draw.getJSONArray("themes").getString(0))
            assertEquals(0, DreamDesign.interludes(draw, 0).length())
            assertEquals(0, DreamDesign.interludes(draw, 5).length())
            assertEquals(3, (0 until 6).sumOf { DreamDesign.interludes(draw, it).length() })
        }
        val single = DreamDesign.draw(JSONObject().put("theme_mode", "single"), Random(7), anchor)
        assertEquals(1, single.getJSONArray("themes").length())
        assertEquals(original, anchor.toString())
    }
    @Test fun numericPresetsKeepTheirExactCountWithoutAllocatingAnArrayForEveryTurn() {
        for (turns in listOf(1, 2, 6, 12, 1000000)) {
            val anchor = JSONObject().put("material", "海边").put("theme", "冒险").put("intensity", "normal")
                .put("rhythm", "custom").put("interactions", turns)
            val draw = DreamDesign.draw(JSONObject().put("theme_mode", "multiple").put("theme_count", 3), Random(10), anchor)
            assertEquals(turns, draw.getInt("interactions"))
            assertTrue(draw.toString().length < 2000)
            assertEquals(DreamDesign.pace(draw, turns - 1), DreamDesign.pace(JSONObject(draw.toString()), turns - 1))
            assertEquals(0, DreamDesign.interludes(draw, 0).length())
            assertEquals(0, DreamDesign.interludes(draw, turns - 1).length())
        }
        assertTrue(DreamResponse.instruction(false, "主体").contains("不能因为本轮文字写完就end"))
    }
    @Test fun projectionExposesOnlyTheCurrentBoxAndPreservesLegacyAndSubjectPrompts() {
        val anchor = JSONObject().put("material", "人物背景").put("theme", "日常").put("intensity", "normal")
            .put("rhythm", "custom").put("interactions", 3)
            .put(DreamRoundDirections.FIELD, DreamRoundDirections.json(mapOf(1 to "首轮指令", 2 to "未来指令", 10 to "隐藏草稿")))
        val design = DreamDesign.draw(JSONObject(), Random(7), anchor)
        val original = design.toString()
        val current = DreamProjection.design(design, 1)
        assertEquals("首轮指令", current.getString("round_direction"))
        assertFalse(current.toString().contains("未来指令"))
        assertFalse(current.toString().contains("隐藏草稿"))
        assertFalse(current.getJSONObject("anchor").has(DreamRoundDirections.FIELD))
        assertTrue(DreamProjection.design(design, 3).getString("round_direction").startsWith("自由发挥"))
        assertFalse(DreamProjection.design(design).has("round_direction"))
        assertEquals(original, design.toString())
        assertEquals(DreamResponse.instruction(false, "主体"), DreamResponse.instruction(false, "主体", true))
        assertFalse(DreamProjection.design(DreamDesign.draw(JSONObject(), Random(8)), 1).has("round_direction"))
    }

    @Test fun materialsAreBoundedShuffledAndDoNotMutateTheirOrigins() {
        val source = JSONObject().put("states", JSONArray((0..15).map { JSONObject().put("id", "state$it").put("value", it)
            .put("understanding", "当前具体的内在感受。".repeat(80)) }))
        val original = source.toString()
        val rows = (0..15).map { DreamDesign.excerpt("m$it", listOf("memory", "chat", "reading", "summary")[it % 4],
            "来源$it。这段原文可以留在原处，不要全部塞进梦境。".repeat(40), JSONObject().put("id", it)) }
        val firstKinds = mutableSetOf<String>()
        for (basis in listOf("materials", "inner_state")) repeat(20) { seed ->
            val result = DreamDesign.select(JSONObject().put("basis", basis), source, rows, 1536, Random(seed))
            assertTrue(SubjectMaterialBudget.estimate(result.toString()) < 1800)
            assertTrue(result.getJSONArray("inner_state").length() > 0)
            assertTrue(result.getJSONArray("materials").length() > 0)
            firstKinds += result.getJSONArray("materials").getJSONObject(0).getString("kind")
            val fit = DreamDesign.fit(result, 400)
            assertTrue(SubjectMaterialBudget.estimate(fit.toString()) <= 400)
        }
        assertTrue(firstKinds.size > 1)
        assertEquals(original, source.toString())
        assertEquals(600, rows.first().getString("text").length)
    }
    @Test fun plainRefusalOrWrongActorCannotBecomeACompletedDream() {
        assertThrows(DreamResponse.Invalid::class.java) { DreamResponse.parse("I cannot participate. <dream_end/>", "subject") }
        assertThrows(DreamResponse.Invalid::class.java) { DreamResponse.parse(response("environment", "continue"), "subject") }
        assertThrows(DreamResponse.Invalid::class.java) { DreamResponse.parse(response("subject", "completed"), "subject") }
        assertEquals("unavailable", DreamResponse.parse(response("subject", "unavailable"), "subject").outcome)
        assertEquals("end", DreamResponse.parse(response("subject", "end"), "subject").outcome)
        for (outcome in listOf("startled_awake", "struggled_awake")) {
            assertEquals(outcome, DreamResponse.parse(response("subject", outcome), "subject").outcome)
            assertThrows(DreamResponse.Invalid::class.java) { DreamResponse.parse(response("environment", outcome), "environment") }
        }
    }
    @Test fun adoptedLongRecordFragmentsRemainAvailableWithoutPendingCandidates() {
        val record = JSONObject().put("record_id", "self-long").put("version", 3).put("offset", 400)
            .put("hash", "original-record-hash").put("text", "我对自己的认识，保留实际读到的原文片段。".repeat(10))
        val seed = JSONObject().put("inner_structure", JSONObject().put("record_fragments", JSONArray().put(record))
            .put("pending", JSONArray().put(JSONObject().put("id", "unadopted").put("text", "尚未采用"))))
        val rows = DreamDesign.stateRows(seed)
        assertEquals(1, rows.size)
        assertEquals("self-long", rows.single().getString("id"))
        val selected = DreamDesign.select(JSONObject().put("basis", "inner_state"), seed, emptyList(), 1536, Random(8))
            .getJSONArray("inner_state").getJSONObject(0)
        assertTrue(selected.getString("text").startsWith("我对自己的认识"))
        assertEquals(400, selected.getJSONObject("locator").getInt("offset"))
        assertTrue(selected.getBoolean("excerpt"))
    }
    private fun response(actor: String, outcome: String) = JSONObject().put("actor", actor).put("outcome", outcome).put("text", "本步内容").toString()
}
