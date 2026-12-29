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

    @Test fun sceneChunksKeepTheUnicodePairTogetherAtTheDisplayBoundary() {
        val prefix = "场".repeat(2499)
        assertEquals(listOf(prefix, "🌱末尾"), dreamTextChunks(prefix + "🌱末尾"))
        assertEquals(listOf(prefix + "末", "尾"), dreamTextChunks(prefix + "末尾"))
    }

    @Test fun oneSearchFindsTheExactReferenceAfterTenNonmatchingPages() = runBlocking {
        val calls = mutableListOf<Int>()
        val found = searchDreamWakingNotes(0) { offset ->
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
        assertEquals(80, found.sourceOffset)
        assertNull(found.nextOffset)
    }

    @Test fun aBoundedOrExhaustedSearchKeepsTheVisibleNotePage() = runBlocking {
        val note = DreamWakingNote("already-found", 1, DreamWakingExcerpt("先找到的随记", listOf(3L)))
        val first = DreamWakingPage(listOf(note), 8)
        val visible = readDreamWakingBrowse(DreamWakingBrowse()) { first }
        val partial = readDreamWakingBrowse(visible.requestNext()) { offset ->
            if (offset == 0) first else DreamWakingPage(emptyList(), offset + 8)
        }

        assertEquals(listOf(note), partial.notes)
        assertTrue(partial.incomplete)
        assertEquals(104, partial.nextOffset)

        val exhausted = readDreamWakingBrowse(partial.requestNext()) { offset ->
            if (offset == 0) first else DreamWakingPage(emptyList(), null)
        }
        assertFalse(exhausted.incomplete)
        assertNull(exhausted.nextOffset)
        assertEquals(listOf(note), exhausted.notes)
    }

    @Test fun anExhaustedEmptyScanCanFindTheSameRestoredSourceKey() = runBlocking {
        val sameKey = note("restored").put("withdrawn", true)
        fun read(offset: Int): DreamWakingPage {
            assertEquals(0, offset)
            val page = JSONObject().put("items", JSONArray().put(sameKey))
            return archivedDreamWakingPage(PrivateStateView.project(page), "role", "dream_process", "original")
        }

        val exhausted = readDreamWakingBrowse(DreamWakingBrowse(), ::read)
        assertTrue(exhausted.pages.isEmpty())
        assertTrue(exhausted.notes.isEmpty())
        assertNull(exhausted.nextOffset)

        sameKey.put("withdrawn", false)
        val renewed = exhausted.revalidate()
        assertEquals(DreamWakingRequest.Search(0), renewed.request)
        val restored = readDreamWakingBrowse(renewed, ::read)
        assertEquals(listOf("restored"), restored.notes.map { it.id })
        assertNull(restored.retry)
    }

    @Test fun aSuccessfulAutomaticReloadClearsItsOwnReadError() = runBlocking {
        val note = DreamWakingNote("first", 1, DreamWakingExcerpt("已核对的随记", listOf(3L)))
        val later = note.copy(id = "second")
        val first = readDreamWakingBrowse(DreamWakingBrowse()) { DreamWakingPage(listOf(note), 8) }
        val second = readDreamWakingBrowse(first.requestNext()) { DreamWakingPage(listOf(later), 16) }
        val failed = readDreamWakingBrowse(second.revalidate()) { offset ->
            assertEquals(8, offset)
            error("暂时无法读取")
        }
        assertEquals(DreamWakingRequest.Show(8), failed.retry)
        assertTrue(failed.notes.isEmpty())

        val restored = readDreamWakingBrowse(failed.revalidate()) { offset ->
            assertEquals(8, offset)
            DreamWakingPage(listOf(later), 16)
        }
        assertEquals(listOf(later), restored.notes)
        assertNull(restored.retry)
        assertEquals(DreamWakingRequest.Search(16), restored.requestNext().request)
    }

    @Test fun automaticInitialSearchSuccessAlsoClearsTheOldSearchError() = runBlocking {
        val failed = readDreamWakingBrowse(DreamWakingBrowse()) { error("暂时无法读取") }
        assertEquals(DreamWakingRequest.Search(0), failed.retry)

        val note = DreamWakingNote("recovered", 1, DreamWakingExcerpt("再次查询的随记", listOf(3L)))
        val restored = readDreamWakingBrowse(failed.revalidate()) { DreamWakingPage(listOf(note), null) }
        assertEquals(listOf(note), restored.notes)
        assertNull(restored.retry)
    }

    @Test fun aFailedSearchKeepsPageAAndRetriesTheSameOffsetAfterRevalidatingA() = runBlocking {
        val note = DreamWakingNote("could-be-withdrawn", 1, DreamWakingExcerpt("先找到的随记", listOf(3L)))
        val updated = note.copy(excerpt = note.excerpt.copy(text = "重新核对的随记"))
        val visible = readDreamWakingBrowse(DreamWakingBrowse()) { DreamWakingPage(listOf(note), 8) }
        val calls = mutableListOf<Int>()
        val failed = readDreamWakingBrowse(visible.requestNext()) { offset ->
            calls.add(offset)
            if (offset == 8) error("读取失败")
            DreamWakingPage(listOf(updated), 8)
        }
        assertEquals(listOf(8, 0), calls)
        assertEquals(listOf(0), failed.pages)
        assertEquals(listOf(updated), failed.notes)
        assertEquals(DreamWakingRequest.Search(8), failed.retry)

        val rechecked = readDreamWakingBrowse(failed.revalidate()) { offset ->
            assertEquals(0, offset)
            DreamWakingPage(listOf(updated), 8)
        }
        assertEquals(DreamWakingRequest.Search(8), rechecked.retry)

        val recovered = readDreamWakingBrowse(rechecked.retryRequest()) { offset ->
            assertEquals(8, offset)
            DreamWakingPage(listOf(note.copy(id = "next")), null)
        }
        assertEquals(listOf(0, 8), recovered.pages)
        assertEquals(1, recovered.pageIndex)
        assertNull(recovered.retry)
    }

    @Test fun backAndSamePageRecheckNeverRevealWithdrawnCachedText() = runBlocking {
        val a = DreamWakingNote("first", 1, DreamWakingExcerpt("此前可见", listOf(3L)))
        val first = readDreamWakingBrowse(DreamWakingBrowse()) { DreamWakingPage(listOf(a), 8) }
        val second = readDreamWakingBrowse(first.requestNext()) { DreamWakingPage(listOf(a.copy(id = "second")), null) }
        val back = second.requestPage(0)
        assertTrue(back.notes.isEmpty())
        val withdrawn = readDreamWakingBrowse(back) { offset ->
            assertEquals(0, offset)
            val page = JSONObject().put("items", JSONArray().put(note("first").put("withdrawn", true)))
            archivedDreamWakingPage(PrivateStateView.project(page), "role", "dream_process", "original")
        }
        assertEquals(listOf(0, 8), withdrawn.pages)
        assertTrue(withdrawn.notes.isEmpty())
        val interrupted = readDreamWakingBrowse(first.requestNext()) { error("无法核对") }
        assertEquals(DreamWakingRequest.Search(8), interrupted.retry)
        assertTrue(interrupted.notes.isEmpty())

        val staleDisplay = first.revalidate()
        assertTrue(staleDisplay.notes.isEmpty())
        val updated = readDreamWakingBrowse(staleDisplay) { offset ->
            assertEquals(0, offset)
            DreamWakingPage(emptyList(), 8)
        }
        assertTrue(updated.notes.isEmpty())
        assertEquals(listOf(0), updated.pages)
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
