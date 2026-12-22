package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.DreamArchive
import com.ai.assistance.operit.core.companion.DreamContinuation
import com.ai.assistance.operit.core.companion.DreamNightPreset
import com.ai.assistance.operit.core.companion.DreamRecall
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.companion.SubjectLife
import com.ai.assistance.operit.core.companion.SubjectOrigins
import com.ai.assistance.operit.core.memory.DailyMemoryRevisionReview
import com.ai.assistance.operit.core.memory.MemoryReplica
import com.ai.assistance.operit.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MindReplicaTest {
    private val wire = object : CompanionWire {
        override suspend fun upload(digest: String, file: File): Unit = error("unexpected upload")
        override suspend fun download(digest: String, file: File): Unit = error("unexpected download")
        override suspend fun post(path: String, data: JSONObject): JSONObject = error("unexpected request")
    }

    @Test fun dreamAndRecallAreReadOnlyAndStayInTheirRole(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = CompanionStore(app)
        val a = MindReplica(app,"a",true)
        val b = MindReplica(app,"b",false)
        val send = CompanionFiles(app,wire,"a")
        val recv = CompanionFiles(app,wire,"b")
        suspend fun copy(key: String) {
            val text = requireNotNull(a.read(key)).toString()
            assertFalse(text.contains("SECRET"))
            val row = recv.decode("mind",send.encode("mind",text))
            b.apply(key,b.read(key)?.toString(),row)
            assertEquals(row.toString(),b.read(key)?.toString())
        }
        fun entry(id: String, parent: String) = JSONObject().put("id",id).put("owner","a").put("parent",parent).put("at",100)
        try {
            val process = "dream:s"
            store.activityWrite("a","dream_process",process,"pending") {
                entry(process,"pending").put("status","running").put("rest_session","s").put("next_step",1)
                    .put("design", JSONObject().put("interactions",3).put("anchor","SECRET"))
                    .put("ingredients","SECRET").put("next_retry_at",300)
            }
            store.activityWrite("a","dream_step","dream:s:0",process) {
                entry("dream:s:0",process).put("step",0).put("status","completed").put("actor","environment")
                    .put("text","海边").put("input","SECRET").put("raw_response","SECRET").put("model_binding","SECRET")
            }
            store.activityWrite("a","dream_step","dream:s:1",process) {
                entry("dream:s:1",process).put("step",1).put("status","partial").put("raw_response","SECRET")
            }
            store.activityWrite("a","life_run","dream-series:s","dream_series") {
                entry("dream-series:s","dream_series").put("number",2).put("choice","continue")
            }
            store.activityWrite("a","life_run","wake:s","technical") { entry("wake:s","technical") }
            store.update("room:a") { it.put("dream_trigger","SUBJECT").put("dream_environment_model","SECRET") }
            DreamNightPreset(app).save("a",null,"海边","美梦","normal","short")
            val pending = requireNotNull(a.read("preset"))
            DreamNightPreset(app).claim("a",process,System.currentTimeMillis())
            store.update("dream-night:b") { it.put("receipt",JSONObject().put("process","keep")) }
            val keys = a.keys()
            assertFalse("life_run:wake:s" in keys)
            assertNull(a.read("dream_step:dream:s:1"))
            for (key in keys) if (a.read(key) != null) copy(key)
            assertEquals("keep",store.read("dream-night:b").getJSONObject("receipt").getString("process"))
            b.apply("preset",b.read("preset")?.toString(),pending)
            assertEquals("used",DreamNightPreset(app).read("b")?.getString("status"))
            assertFalse(store.read("room:b").has("dream_environment_model"))
            assertEquals("海边",DreamArchive(app).detail("b","dream_process",process)?.getJSONArray("segments")?.getJSONObject(0)?.getString("text"))
            SubjectLife(app).recover("b")
            val remote = requireNotNull(store.activityRead("b","dream_process",process))
            assertEquals("running",remote.getString("status"))
            assertFalse(DreamContinuation.sameSleep(remote,JSONObject().put("state","resting").put("session_id","s")))
            val awake = JSONObject().put("content",JSONObject().put("state","awake").put("previous_rest_version",2)
                .put("previous_rest","s").put("actual_end",300))
            assertNull(DreamRecall(app).pending("b",awake))
            assertTrue(requireNotNull(store.activityRead("b","life_run","dream-series:s")).getBoolean("replica_only"))
            assertNull(store.activityRead("b","life_run","wake:s"))
            val origin = JSONObject().put("kind","thought").put("owner","a").put("id","t").put("version",2)
            for (time in listOf(200L,100L)) {
                val event = SubjectOrigins.event("window","frame$time","surfaced","PROVIDED",time,origin)
                store.activityTransaction("a") { it.recordRecall("window",listOf(event,event)) }
                val key = a.keys().single { it.startsWith("recall_history:") }
                copy(key)
                copy(key)
            }
            assertEquals(2,store.recentRecall("b","window",0).size)
            assertTrue(store.recentRecall("b","other",0).isEmpty())
            assertEquals(200L,requireNotNull(store.activityRead("b","recall_surface","6:window:thought:t")).getLong("at"))
            assertTrue(store.recentRecall("unpaired","window",0).isEmpty())
        } finally { a.close(); b.close(); AppDatabase.closeDatabase() }
    }

    @Test fun reviewDoesNotReplayAndConcurrentTurnReceiptsConverge(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val source = MindReplica(app,"mine",false)
        fun attention(chat: String, seen: Long, surfaced: Long, reply: String) = JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("chat",chat).put("frame","f").put("at",1L)
                .put("wake",0).put("payload",JSONObject().put("rows",JSONArray())).put("reply",reply)))
            .put("seen",JSONArray().put(JSONObject().put("uuid","u").put("seen",seen).put("surfaced",surfaced)))
        try {
            val before = attention("one",10,9,"")
            val after = attention("one",20,3,"已读")
            val merged = MemoryReplica.combine(before,after)
            assertEquals(merged.toString(),MemoryReplica.combine(after,before).toString())
            source.apply("attention",null,merged)
            source.apply("attention",merged.toString(),attention("two",30,2,"另一个窗口"))
            val receipt = requireNotNull(source.read("attention"))
            assertEquals(2,receipt.getJSONArray("turns").length())
            assertEquals("已读",receipt.getJSONArray("turns").getJSONObject(0).getString("reply"))
            assertEquals(9,receipt.getJSONArray("seen").getJSONObject(0).getInt("surfaced"))
            assertEquals(30,receipt.getJSONArray("seen").getJSONObject(0).getInt("seen"))
            assertTrue(runCatching { source.apply("attention",null,merged) }.isFailure)
            val review = JSONObject().put("uuid","u").put("version",2).put("refs",JSONArray()).put("links",JSONArray())
                .put("result",JSONObject().put("memory_version",2).put("reason","已核对").put("results",JSONArray()))
            source.apply("review:u:2",null,review)
            DailyMemoryRevisionReview(app).enqueue("mine","u",2,JSONArray(),JSONArray())
            assertEquals(review.toString(),requireNotNull(source.read("review:u:2")).toString())
            assertTrue(runCatching { DailyMemoryRevisionReview(app).get("mine","u:2") }.isFailure)
            assertNull(MemoryReplica(app,"other").review("u:2"))
            assertNull(MemoryReplica(app,"other").attention())
        } finally { source.close(); AppDatabase.closeDatabase() }
    }
}
