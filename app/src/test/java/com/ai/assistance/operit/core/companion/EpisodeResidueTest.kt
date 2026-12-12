package com.ai.assistance.operit.core.companion

import android.app.Application
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EpisodeResidueTest {
    private fun episode(id: String, intensity: Double?, category: String = "foundation:emotion:sadness") =
        JSONObject().put("id", id).put("version", 1).put("owner", "one").put("parent", category)
            .put("storage_kind", "episode").put("at", 1000L)
            .put("content", JSONObject().put("category_ref", category)
                .put("intensity", intensity ?: JSONObject.NULL)
                .put("original_sources", JSONObject().put("msg:$id", JSONObject().put("hash", "ref:$id"))))

    private fun journal(items: List<JSONObject>) =
        JSONObject().put("schema", 1).put("id", "frame").put("rows", JSONArray(items))

    @Test fun unionRuleAndNaturalDecayUseEachSourcesOwnScaleAndNoClockChangesSentiment() {
        val data = JSONObject().apply { SubjectStateBoundary.adopt(this, "one", "internal-state") }
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "residue-${java.util.UUID.randomUUID()}.sqlite")
        val rule = JSONObject().put("id", "episode:held").put("parent", "combined").put("version", 1)
            .put("storage_kind", "inner_time").put("owner", "one")
            .put("content", JSONObject().put("member_version", 1).put("curve", "hold")
                .put("anchor_value", 65.0).put("anchor_at", 1000L))
        InternalStateArchive(file, "internal-state:one").use { store ->
            store.applyCategoryJournal(journal(listOf(episode("past", 0.4), episode("held", 65.0), rule,
                episode("unknown", null, "foundation:feeling:unreconciled"),
                episode("love", 0.9, "foundation:sentiment:love"))))
            fun summary(at: Long): Map<String, JSONObject> {
                val result = store.episodeResidue(data, at, "chat")
                return (0 until result.length()).map { result.getJSONObject(it) }.associateBy { it.getString("category_ref") }
            }
            val now = summary(7_201_000L)
            assertEquals(1.066, now.getValue("foundation:emotion:sadness").getDouble("overlap"), 0.001)
            assertEquals(1, now.getValue("foundation:feeling:unreconciled").getInt("unknown"))
            assertTrue(now.getValue("foundation:feeling:unreconciled").isNull("overlap"))
            val later = summary(700_000_000L)
            assertEquals(1, later.getValue("foundation:emotion:sadness").getInt("sources"))
            assertEquals(1.0, later.getValue("foundation:sentiment:love").getDouble("overlap"), 0.0)
            assertEquals(0.4, store.categoryRow("episode", "past")!!.getJSONObject("content").getDouble("intensity"), 0.0)
        }
    }

    @Test fun manyEpisodesKeepRecentAndRotateOlderWithoutDisclosingPrivateOrOtherAssistantMaterial() {
        val data = JSONObject().apply { SubjectStateBoundary.adopt(this, "one", "internal-state") }
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "residue-${java.util.UUID.randomUUID()}.sqlite")
        val rows = (0 until 100).map { i ->
            val row = episode("e$i", 0.8)
            if (i == 99) row.put("owner", "other")
            if (i == 98) row.put("subject_private_material", true)
            if (i == 97) row.put("local_chat", "elsewhere")
            if (i in 36..67) row.put("subject_private_material", true)
            row
        }
        InternalStateArchive(file, "internal-state:one").use { store ->
            store.applyCategoryJournal(journal(rows))
            val first = store.episodeResidue(data, 1000L, "chat").getJSONObject(0)
            assertTrue(first.getBoolean("partial"))
            assertEquals(29, first.getInt("sources"))
            assertFalse(first.toString().contains("e99"))
            val next = store.episodeResidue(data.put("material_query_cursor", 1), 1000L, "chat").getJSONObject(0)
            assertEquals(61, next.getInt("sources"))
        }
    }
}
