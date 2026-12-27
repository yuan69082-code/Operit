package com.ai.assistance.operit.ui.features.settings.screens

import com.ai.assistance.operit.core.companion.PrivateStateView
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamArchiveFollowupTest {
    @Test fun dateFilterUsesTheCompleteLocalDayAcrossAClockChange() {
        val zone = ZoneId.of("America/New_York")
        val spring = dreamArchiveDayBounds(LocalDate.of(2026, 3, 8), zone)
        val autumn = dreamArchiveDayBounds(LocalDate.of(2026, 11, 1), zone)

        assertEquals(Instant.parse("2026-03-08T05:00:00Z").toEpochMilli(), spring.startInclusive)
        assertEquals(Duration.ofHours(23).toMillis(), spring.endExclusive - spring.startInclusive)
        assertEquals(Duration.ofHours(25).toMillis(), autumn.endExclusive - autumn.startInclusive)
    }

    @Test fun cardExcerptLeavesUnsupportedDataBlankAndPreservesSceneText() {
        assertNull(dreamSceneExcerpt(JSONObject().put("anchor", "私有材料")))
        assertNull(dreamSceneExcerpt(" \n "))
        assertEquals("雨停在窗沿。", dreamSceneExcerpt(" \n 雨停在窗沿。 \n 第二行"))
        assertEquals("🌙".repeat(76) + "…", dreamSceneExcerpt("🌙".repeat(77)))
    }

    @Test fun onlyAnExplicitForwardSegmentOffsetCanOpenTheTwentyFirstSegment() {
        assertEquals(20, dreamNextSegmentOffset(20, 0))
        assertNull(dreamNextSegmentOffset(JSONObject.NULL, 0))
        assertNull(dreamNextSegmentOffset("20", 0))
        assertNull(dreamNextSegmentOffset(20.1, 0))
        assertNull(dreamNextSegmentOffset(20, 20))
    }

    @Test fun oneSearchFindsTheExactReferenceAfterTenNonmatchingPages() = runBlocking {
        val calls = mutableListOf<Int>()
        val found = searchDreamWakingNotes(0, emptySet()) { offset ->
            calls.add(offset)
            val page = JSONObject().put("items", JSONArray()
                .put(note("other-role", owner = "other"))
                .put(note("wrong-kind", kind = "dream"))
                .put(note("wrong-dream", dream = "other"))
                .put(note("no-version", version = 0))
                .put(note("withdrawn").put("withdrawn", true)))
            if (offset < 80) page.put("next_offset", offset + 8)
            else page.getJSONArray("items").put(note("matched"))
            archivedDreamWakingPage(PrivateStateView.project(page), "role", "dream_process", "original")
        }

        assertEquals((0..80 step 8).toList(), calls)
        assertEquals(listOf("matched"), found.notes.map { it.id })
        assertEquals(listOf(3L), found.notes.single().excerpt.citedVersions)
        assertNull(found.nextOffset)
    }

    @Test fun aBoundedOrExhaustedSearchKeepsTheVisibleNotePage() = runBlocking {
        val note = DreamWakingNote("already-found", 1, DreamWakingExcerpt("先找到的随记", listOf(3L)))
        val visible = DreamWakingBrowse().requestNext().complete(DreamWakingPage(listOf(note), 8))
        val pending = searchDreamWakingNotes(8, setOf(note.id)) { offset -> DreamWakingPage(listOf(note), offset + 8) }
        val partial = visible.requestNext().complete(pending)

        assertEquals(listOf(note), partial.notes)
        assertTrue(partial.incomplete)
        assertEquals(104, partial.nextOffset)

        val empty = searchDreamWakingNotes(104, setOf(note.id)) { DreamWakingPage(emptyList(), null) }
        val exhausted = partial.requestNext().complete(empty)
        assertFalse(exhausted.incomplete)
        assertNull(exhausted.nextOffset)
        assertEquals(listOf(note), exhausted.notes)
    }

    @Test fun aFailedRecheckDropsCachedProseAndKeepsTheExactRetryOffset() {
        val note = DreamWakingNote("could-be-withdrawn", 1, DreamWakingExcerpt("先找到的随记", listOf(3L)))
        val visible = DreamWakingBrowse().requestNext().complete(DreamWakingPage(listOf(note), 8))
        val failed = visible.requestNext().fail()

        assertTrue(failed.failed)
        assertTrue(failed.notes.isEmpty())
        assertTrue(failed.pages.isEmpty())
        assertEquals(8, failed.requestNext().requestOffset)
    }

    private fun note(
        id: String,
        owner: String = "role",
        kind: String = "dream_process",
        dream: String = "original",
        version: Int = 3,
    ) = JSONObject()
        .put("id", id).put("owner", owner).put("storage_kind", "waking_note").put("kind", "waking")
        .put("visibility", "user_visible_private_domain")
        .put("content", JSONObject().put("origin", "explicit_model_display_note").put("text", "一小段随记。"))
        .put("origins", JSONArray().put(JSONObject().put("owner", owner).put("kind", kind).put("id", dream).put("version", version)))
}
