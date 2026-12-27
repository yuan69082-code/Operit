package com.ai.assistance.operit.core.companion

import android.app.Application
import java.io.File
import java.util.UUID
import kotlin.math.exp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EpisodeClockArchiveTest {
    @Test fun compactResidueAndFullDetailShareEachVersionsPauseCounter() {
        val data = JSONObject().apply { SubjectStateBoundary.adopt(this, "one", "internal-state") }
        val clock = JSONObject().put("paused_elapsed", 100_000L)
        data.put("foundation_state", clock)
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "clock-${UUID.randomUUID()}.sqlite")
        fun episode(id: String, age: Long, prior: Long) = JSONObject()
            .put("storage_kind", "episode").put("parent", "foundation:emotion:surprise")
            .put("id", id).put("owner", "one").put("version", 1)
            .put("at", 200_000L - age).put("paused_elapsed", prior)
            .put("content", JSONObject().put("category_ref", "foundation:emotion:surprise").put("intensity", 1.0)
                .put("original_sources", JSONObject().put(id, JSONObject().put("hash", "ref:$id"))))
        val rows = JSONArray().put(episode("old", 110_000L, 0L)).put(episode("new", 5_000L, 100_000L))
            .put(episode("outside", 15_000L, 100_000L).put("local_chat", "other"))
            .put(episode("private", 20_000L, 100_000L).put("subject_private_material", true))
        InternalStateArchive(file, "internal-state:one").use { archive ->
            archive.applyCategoryJournal(JSONObject().put("schema", 1).put("id", "frame").put("rows", rows))
        }
        clock.put("paused_at", 200_000L)
        InternalStateArchive(file, "internal-state:one").use { archive ->
            val samples = archive.episodeResidue(data, 260_000L, "chat").getJSONObject(0).getJSONArray("sample")
            val values = (0 until samples.length()).associate { i ->
                val sample = samples.getJSONArray(i)
                sample.getString(0) to sample.getDouble(1)
            }
            assertEquals(setOf("old", "new"), values.keys)
            assertEquals(exp(-10.0 / 30), values.getValue("old"), 1e-9)
            assertEquals(exp(-5.0 / 30), values.getValue("new"), 1e-9)
            for ((id, actual) in values) {
                val row = requireNotNull(archive.categoryRow("episode", id))
                assertEquals(actual, CategoryEvents.timeView(data, row, 260_000L)
                    .getJSONObject("time_projection").getDouble("intensity"), 1e-9)
                assertEquals(1.0, row.getJSONObject("content").getDouble("intensity"), 0.0)
            }
        }
    }
}
