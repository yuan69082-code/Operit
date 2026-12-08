package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryIndexTest {
    private lateinit var database: AppDatabase
    private lateinit var index: DailyMemoryIndex
    private lateinit var store: DailyMemoryStore
    private val db get() = database.openHelper.writableDatabase
    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(db); index = DailyMemoryIndex(db); store = DailyMemoryStore(db)
        store.activate("a", "Asia/Shanghai", 1); store.activate("b", "Asia/Shanghai", 1)
    }
    @After fun close() = database.close()
    private fun put(id: String, text: String, actor: String = "a", at: Long = 10, version: Int = 1, acknowledge: Boolean = true,
                    vector: FloatArray? = null, links: JSONArray = JSONArray()) {
        index.put(actor, id, version, id, text, emptyList(), "event", at, 100, "model", vector, links)
        if (acknowledge) store.registerRecord(actor, id, version, JSONObject().put("title", id).put("kind", "event").put("layer", 1)
            .put("importance", 0.5).put("protected", false).put("state", "active"), at, "op:$id", 100)
    }
    @Test fun projectedButUnacknowledgedVersionIsInvisibleAndAnotherActorCannotReadIt() = runBlocking {
        put("one", "牛奶", acknowledge = false)
        assertEquals(0, index.search("a", "牛奶").getJSONArray("items").length())
        put("one", "牛奶")
        assertEquals(1, index.search("a", "牛奶").getJSONArray("items").length())
        assertEquals(0, index.search("b", "牛奶").getJSONArray("items").length())
        assertThrows(IllegalArgumentException::class.java) { index.detail("b", "one", 0) }
        put("one", "豆浆", version = 2, acknowledge = false)
        assertEquals(0, index.search("a", "豆浆").getJSONArray("items").length())
        put("one", "豆浆", version = 2)
        assertEquals(1, index.search("a", "豆浆").getJSONArray("items").length())
    }
    @Test fun semanticSearchFindsDifferentWordsAndDoesNotMixEmbeddingModels() = runBlocking {
        put("one", "温暖的早餐", vector = floatArrayOf(1f, 0f))
        put("two", "远方的山", vector = floatArrayOf(0f, 1f))
        val found = index.search("a", "晨间", floatArrayOf(1f, 0f), "model", "ready")
        assertEquals("one", found.getJSONArray("items").getJSONObject(0).getString("uuid"))
        assertEquals(0, index.search("a", "晨间", floatArrayOf(1f, 0f), "other", "ready").getJSONArray("items").length())
        assertEquals(0, store.effectiveDays("a"))
    }
    @Test fun independentExperiencesKeepTheirSequenceAndGraphExpansionIsBounded() = runBlocking {
        put("milk", "牛奶")
        fun edge() = JSONArray().put(JSONObject().put("target_uuid", "milk").put("type", "about").put("description", "这次经历涉及牛奶"))
        put("old", "当时报告不舒服", at = 10, links = edge())
        put("new", "这次报告口感好，尚未确认耐受", at = 20, links = edge())
        val history = index.timeline("a", "milk", 0).getJSONArray("items")
        assertEquals(listOf("new", "old"), (0 until history.length()).map { history.getJSONObject(it).getString("uuid") })
        assertTrue(index.search("a", "牛奶").getJSONArray("items").toString().contains("尚未确认耐受"))
        assertEquals("当时报告不舒服", index.detail("a", "old", 0).getString("text"))
    }
    @Test fun revisionReviewIsDurableIsolatedAndWaitsForPublicationAcknowledgement() {
        put("milk","旧认识")
        put("milk","修正认识",version=2,acknowledge=false)
        val queue=DailyMemoryRevisionReview(db)
        assertEquals(0,queue.page("a").getJSONArray("items").length())
        put("milk","修正认识",version=2)
        assertEquals(1,queue.page("a").getJSONArray("items").length())
        assertEquals(0,queue.page("b").getJSONArray("items").length())
        assertEquals(2,DailyMemoryRevisionReview(db).get("a","milk:2").getInt("current_version"))
        // Index repair cannot duplicate a review; a further correction gets its own receipt.
        put("milk","修正认识",version=2)
        assertEquals(1,queue.page("a").getJSONArray("items").length())
        put("milk","再核实",version=3)
        assertEquals(2,queue.page("a").getJSONArray("items").length())
        assertThrows(IllegalArgumentException::class.java) { queue.get("b","milk:2") }
    }
    @Test fun revisionRetainsRemovedStateBindingsForReview() {
        val refs=JSONArray().put(JSONObject().put("kind","direction").put("id","goal").put("version",1))
        index.put("a","milk",1,"milk","旧认识",emptyList(),"event",10,100,"model",null,JSONArray(),refs)
        put("milk","旧认识")
        // Reinstall explicit refs, then remove them in the correction. The old reference must not disappear.
        index.put("a","milk",1,"milk","旧认识",emptyList(),"event",10,100,"model",null,JSONArray(),refs)
        put("milk","修正",version=2)
        assertEquals("goal",DailyMemoryRevisionReview(db).get("a","milk:2").getJSONArray("related_state").getJSONObject(0).getString("id"))
        assertEquals(0,store.effectiveDays("a"))
    }
    @Test fun keywordSyntaxIsDataAndLargeMatchesAreReportedAsLimited() = runBlocking {
        repeat(110) { put("milk:$it", "牛奶与生活", at = it.toLong()) }
        val result = index.search("a", "牛奶\" OR * (生活)")
        assertTrue(result.getBoolean("lexical_limited"))
        assertTrue(result.getJSONArray("items").length() <= 6)
        assertEquals(0, store.effectiveDays("a"))
    }
}
