package com.ai.assistance.operit.core.companion

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DreamInspirationTest {
    private val now = 1760000000000L
    private fun dream(mode: String = "auto") = JSONObject().put("id", "dream:old").put("rest_session", "old")
        .put("status", "completed").put("storage_kind", "dream_process").put("at", now - 86400000L)
        .put("owner", "self").put("source_chat", "solo").put("next_step", 6).put("version", 4)
        .put("dream_review", JSONObject().put("recurrence", mode))

    private fun choices(row: JSONObject, linked: Boolean = true) = (0 until 240).map { seed ->
        DreamInspiration.recurrence(row, "self", "solo", "new", now, linked, Random(seed))
    }.toSet()

    @Test fun automaticCrossNightDreamIsOptionalAndRequiresEvidence() {
        assertEquals(setOf<String?>(null), choices(dream(), false))
        assertTrue(choices(dream()).any { it != null })
        assertTrue(null in choices(dream()))
        assertTrue("continue" in choices(dream("continue"), false))
        assertTrue("revisit" in choices(dream("revisit"), false))
    }

    @Test fun explicitBoundariesWinOverAStrongLink() {
        val archived = dream("continue").apply { getJSONObject("dream_review").put("retention", "archive") }
        val expired = dream("revisit").apply { getJSONObject("dream_review").put("retain_until", now - 1) }
        for (row in listOf(archived, expired, dream("release"), dream("pause"),
            dream().put("owner", "another"), dream().put("source_chat", "another"), dream().put("rest_session", "new"))) {
            assertEquals(row.toString(), setOf<String?>(null), choices(row))
        }
    }

    @Test fun stimulusNeverPassesThroughTextLabelsOrPrivateKeys() {
        for (category in listOf("foundation:emotion:joy", "custom:私人分类", "foundation:emotion:秘密")) {
            val raw = JSONObject().put("id", "privateId").put("category_ref", category).put("version", 42)
                .put("understanding", "白天聊过的原文").put("objects", "人名")
            val hint = DreamInspiration.stimulus(raw)
            assertEquals("stimulus", hint.getString("kind"))
            assertTrue(hint.getString("text").isNotBlank())
            for (piece in listOf("privateId", "私人分类", "秘密", "白天聊过的原文", "人名", "category_ref", "foundation:"))
                assertFalse(hint.toString().contains(piece))
        }
    }

    @Test fun rotationAvoidsStaleSamplesAndStillWorksWithAnEmptyPool() {
        val rows = listOf("stale","fresh").map { JSONObject().put("record_id", it).put("id", it).put("text", it) }
        val used = setOf("stale")
        assertNull(DreamInspiration.preferFresh(emptyList(), used, Random(1)))
        val draws = (0 until 200).map { DreamInspiration.preferFresh(rows, used, Random(it))?.getString("record_id") }
        assertTrue(draws.count { it == "fresh" } > draws.count { it == "stale" })
        val themes = listOf("日常", "恐惧", "冒险", "荒诞")
        val changes = (0 until 200).map { DreamInspiration.themes(themes.take(2), themes, themes.take(2).toSet(), Random(it)) }
        assertTrue(changes.all { it.size == 2 && it.toSet().size == 2 && themes.containsAll(it) })
        assertTrue(changes.any { it.toSet() != themes.take(2).toSet() })
    }
}
