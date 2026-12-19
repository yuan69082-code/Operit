package com.ai.assistance.operit.core.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DailyMemoryReflectionTest {
    private fun point(key: String, quote: String) = JSONObject().put("source", key).put("start", 0).put("quote", quote)
    private fun source(id: String, message: Int, quote: String) = JSONObject()
        .put("actor", "a").put("chat", "private").put("message", message).put("id", id)
        .put("author", "user").put("at", 1000L * message).put("text", quote)
    private fun sources() = mapOf("a1" to source("a1", 1, "我喜欢雪"), "a2" to source("a2", 2, "下雪不想出门"))
    private fun request(type: String = "pattern") = JSONObject()
        .put("operation_id", "one").put("reason", "对照原文").put("change", "development")
        .put("memory", JSONObject().put("title", "雪天").put("text", "喜欢雪可能和出门无关")
            .put("importance", 0.4).put("protected", false).put("layer", 1)
            .put("tags", JSONArray(listOf("天气", "雪"))).put("kind", "interpretation").put("state", "uncertain"))
        .put("evidence", JSONArray().put(point("a1","我喜欢雪")).put(point("a2","下雪不想出门")))
        .put("reflection", JSONObject().put("type", type).put("check", "下次要确认天气和出行的关系"))

    private fun prepare(row: JSONObject, selected: Map<String, JSONObject> = sources()) =
        DailyMemoryReflection.prepare(row, selected, mapOf("old" to 2))

    @Test fun verifiedInterpretationIsTentativeAndDoesNotMutateTheOriginals() {
        val input = request()
        val selected = sources()
        val original = input.toString()
        val messages = selected.mapValues { it.value.toString() }
        val prepared = prepare(input, selected)
        assertEquals("interpretation", prepared.getJSONObject("memory").getString("kind"))
        assertEquals("uncertain", prepared.getJSONObject("memory").getString("state"))
        assertEquals(original, input.toString())
        assertEquals(messages, selected.mapValues { it.value.toString() })
        for ((key, value) in listOf("kind" to "fact", "state" to "active")) {
            val bad = request().apply { getJSONObject("memory").put(key, value) }
            assertThrows(IllegalArgumentException::class.java) { prepare(bad) }
        }
    }

    @Test fun twoSlicesOfOneMessageAndUnrelatedPrivateDataCannotBecomeAPattern() {
        for ((field, value) in listOf("message" to 1, "actor" to "other", "chat" to "other", "author" to "dream")) {
            val selected = sources()
            selected.getValue("a2").put(field, value)
            assertThrows(field, IllegalArgumentException::class.java) { prepare(request(), selected) }
        }
        val one = request().apply { getJSONArray("evidence").remove(1) }
        assertThrows(IllegalArgumentException::class.java) { prepare(one) }
        val fabricated = request().apply { getJSONArray("evidence").getJSONObject(1).put("quote", "不喜欢雪") }
        assertThrows(IllegalArgumentException::class.java) { prepare(fabricated) }
    }

    @Test fun replayingTheSameActionCannotInventAnotherFailure() {
        fun receipt(id: String, action: String, version: Int) = source(id, 0, JSONObject()
            .put("action_id", action).put("version", version).put("result", "超时").toString())
            .put("author", "tool_result")
        val a = "outcome:one"
        val b = "outcome:two"
        val row = request("lesson").put("evidence", JSONArray().put(point(a, "超时")).put(point(b, "超时")))
        row.getJSONObject("reflection").put("failed_attempt", "上传文件超时").put("next_time", "先核实上次的回执")
        val first = receipt(a, "send-1", 1)
        assertThrows(IllegalArgumentException::class.java) {
            prepare(row, mapOf(a to first, b to receipt(b, "send-1", 2)))
        }
        val result = prepare(row, mapOf(a to first, b to receipt(b, "send-2", 1)))
        assertTrue(result.getJSONObject("memory").getString("text").contains("先核实上次的回执"))
    }

    @Test fun aCorrectionNeedsAnActualContradictionAndTheReviewedRevision() {
        val row = request("correction")
        val edge = JSONObject().put("type", "contradicts").put("target_uuid", "old")
            .put("description", "过去将喜欢雪理解成想出门").put("expected_version", 2)
        row.put("links", JSONArray().put(edge))
        assertThrows(IllegalArgumentException::class.java) { prepare(row) }
        row.getJSONObject("reflection").put("counterexample", "下雪不想出门")
        prepare(row)
        for ((key, value) in listOf("type" to "related", "target_uuid" to "another", "expected_version" to 1)) {
            val stale = JSONObject(row.toString())
            stale.getJSONArray("links").getJSONObject(0).put(key, value)
            assertThrows(key, IllegalArgumentException::class.java) { prepare(stale) }
        }
    }

    @Test fun aLessonRequiresBothTheFailureAndANextStep() {
        val row = request("lesson")
        assertThrows(IllegalArgumentException::class.java) { prepare(row) }
        row.getJSONObject("reflection").put("failed_attempt", "未经确认就提议出门")
        assertThrows(IllegalArgumentException::class.java) { prepare(row) }
        row.getJSONObject("reflection").put("next_time", "先问今天想不想出门")
        prepare(row)
    }

    @Test fun editorialNoiseIsNotANewExperienceButRealChangesRemainVisible() {
        val original = prepare(request())
        val retry = JSONObject(original.toString()).put("operation_id", "retry").put("reason", "再次核实")
        retry.getJSONObject("memory").put("tags", JSONArray(listOf("雪", "天气")))
        val evidence = retry.getJSONArray("evidence")
        retry.put("evidence", JSONArray().put(evidence.get(1)).put(evidence.get(0)))
        assertTrue(DailyMemoryReflection.samePublication(original, retry))
        retry.getJSONObject("memory").put("text", "只知道她今天不想出门")
        assertFalse(DailyMemoryReflection.samePublication(original, retry))
        val another = JSONObject(original.toString())
        another.getJSONArray("evidence").getJSONObject(0).put("source", "other")
        assertFalse(DailyMemoryReflection.samePublication(original, another))
    }
}
