package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.companion.InternalStateFrame
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.companion.SubjectMaterialBudget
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
import kotlin.random.Random

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyRecallFairnessTest {
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase

    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        for (actor in listOf("A", "B")) DailyMemoryStore(db).activate(actor, "Asia/Shanghai", 1)
    }
    @After fun close() = database.close()

    private val index get() = DailyMemoryIndex(db)
    private val reader get() = AttentionReader(db)
    private val ledger get() = MemoryTurnLedger(db)
    private val query = "下班过桥去取修好的蓝伞，还赶得上吗？"
    private val vector = floatArrayOf(1f, 0f)
    private val now = 1_800_000_000_000L

    private fun save(id: String, title: String, text: String, at: Long, embedding: FloatArray? = null,
                     actor: String = "A", revision: Int = 1) {
        index.put(actor, id, revision, title, text, emptyList(), "fact", at, 10, "model", embedding, JSONArray())
        DailyMemoryStore(db).registerRecord(actor, id, revision, JSONObject().put("kind", "fact")
            .put("title", title).put("importance", 0.5).put("layer", 1).put("protected", false)
            .put("state", "uncertain"), at, "op:$id:$revision", 10)
    }

    private fun request(rows: List<JSONObject>, turn: Int): InternalStateFrame {
        val materials = rows.map { reader.material("A", it, "related", "话题", 88, MemoryAttention.terms(query)) }
        val source = JSONObject().put("inner_structure", JSONObject()).put("category_events", JSONObject())
            .put("unions", JSONObject()).put("retrieved_materials", JSONArray(materials))
        val decisions = JSONArray()
        val projected = SubjectMaterialBudget.select(source, 4096, decisions)
        val sent = projected.getJSONArray("retrieved_materials").memoryRows()
        val frame = InternalStateFrame("frame$turn", "A", "chat", 1, now + turn, emptySet(), emptyMap(), 0,
            materialSources = sent.associate { it.getString("id") to it.toString() }, dailyMemory = true,
            materialTokenLimit = 4096, materialDecisions = decisions.memoryRows().map { it.toString() })
        val staged = CurrentRequestContext.stage(listOf(PromptTurn(PromptTurnKind.USER, query)),
            RuntimeContextSections(state = "\n[Internal State 本轮名录与选择]\n$projected\n", internalStateFrame = frame))
        val bound = CurrentRequestContext.finalizeBoundRequest(staged, query, CurrentRequestContext.internalStateFrame(staged))
        val text = bound.last().content
        assertTrue(text.endsWith(query))
        assertFalse(text.contains("薄荷") || text.contains("其他助手"))
        assertEquals(2, sent.size)
        for (row in sent) {
            assertTrue(text.contains(row.toString()))
            assertEquals("get", row.getJSONObject("locator").getString("action"))
            assertEquals(1, row.getJSONObject("locator").getInt("revision"))
        }
        return requireNotNull(CurrentRequestContext.internalStateFrame(bound))
    }

    @Test fun onlyDeliveredPairsRotateAndTheCurrentHeadStaysFirst(): Unit = runBlocking {
        save("new", "过桥取蓝伞", "下班过桥去取修好的蓝伞，店家改了关门时间", 100)
        save("literal", "蓝伞", "取修好的蓝伞请带好票据", 60)
        save("syn", "雨具铺", "靛青色那把，六时打烊", 50, vector)
        save("old", "河岸修理铺", "蓝伞、过桥，末班渡船停靠东岸", 1)
        save("noise", "花盆", "薄荷换土", 80, floatArrayOf(0f, 1f))
        save("other", "蓝伞", "其他助手$query", 110, vector, "B")
        val keys = MemoryAttention.terms(query)
        val matched = index.search("A", query, vector, "model", automatic = true)
            .getJSONArray("items").memoryRows().filter { MemoryAttention.relevant(it, keys) }
        assertEquals(listOf("new", "literal", "syn", "old"), matched.map { it.getString("uuid") })
        fun choose(t: Int, chat: String = "chat", input: String = query) =
            reader.companionMatch("A", chat, input, matched, now + t).getString("uuid")
        request(matched.take(2), 0)
        assertEquals("literal", choose(1))
        val sequence = (1..10).map { turn ->
            val id = choose(turn)
            val pair = listOf(matched.first(), matched.single { it.getString("uuid") == id })
            val frame = request(pair, turn)
            assertEquals(0, MemoryTurnLedger.projection(frame).getInt("omitted"))
            ledger.provided(frame)
            id
        }
        assertEquals(mapOf("literal" to 4, "syn" to 3, "old" to 3), sequence.groupingBy { it }.eachCount())
        assertEquals("literal", choose(11, chat = "other"))
        assertEquals("literal", choose(11, input = "请查「蓝伞」"))
        assertEquals("literal", choose(11, input = "蓝伞"))
        db.execSQL("INSERT INTO dm_edge VALUES('A','new','literal','updates','改时',1)")
        assertEquals("literal", choose(11))
        db.execSQL("DELETE FROM dm_edge WHERE actor='A'")
        save("literal", "蓝伞", "蓝伞改用新票据", 110, revision = 2)
        val updated = matched.toMutableList().apply { set(1, requireNotNull(index.row("A", "literal"))) }
        assertEquals(2, reader.companionMatch("A", "chat", query, updated, now + 11).getInt("version"))
    }

    @Test fun weakRecentMatchesCannotHideTheExactOldPhraseOrBecomeEdges(): Unit = runBlocking {
        save("exact", "蓝伞", "下班过桥去取修好的蓝伞", 1)
        repeat(96) { save("weak$it", "花盆", "下班后给薄荷浇水", 100L + it) }
        val found = index.search("A", query, automatic = true)
        assertTrue(found.getBoolean("lexical_limited"))
        val rows = found.getJSONArray("items").memoryRows()
        assertEquals(listOf("exact", "weak95", "weak94", "weak93", "weak92", "weak91"), rows.map { it.getString("uuid") })
        assertTrue(rows.all { it.getString("selection_reason") == "keyword_or_semantic" })
        assertEquals(listOf("exact"), rows.filter { MemoryAttention.relevant(it, MemoryAttention.terms(query)) }.map { it.getString("uuid") })
    }

    @Test fun clippedLegacyIdsKeepTheDateWarningAndACompleteMatch() {
        val raw = "历史迁入，原编号 " + "河".repeat(110) + "；原文仅记日期，时刻不详；旧记录的陈述，不是今天新发生或新确认的事实。\n" +
            "🌉".repeat(70) + "蓝伞暗号豆花" + "🌉".repeat(60)
        save("long", "蓝伞", raw, 1)
        val card = reader.material("A", requireNotNull(index.row("A", "long")), "related", "话题", 88, listOf("蓝伞"))
        val text = card.getString("text")
        assertTrue(text.length <= 88 && text.contains("时刻不详") && text.contains("蓝伞暗号豆花"))
        assertEquals(text, String(text.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertEquals(raw, index.detail("A", card.getJSONObject("locator").getString("uuid"), 0).getString("text"))
    }

    @Test fun aMissingDateNeedsARealHistoricalOriginAnOlderRegistrationAndACue() {
        val cues = NaturalMemory.cues(JSONObject(), "chat", query)
        assertTrue("蓝伞" in cues && cues.size <= 6)
        save("old", "蓝伞", "过桥带票据", 0)
        fun choose(at: Long, cue: String) = NaturalMemory(db).choose("A", at, mapOf(cue to "话题"), emptySet(), Random(1))
        assertNull(choose(now, "蓝伞"))
        val store = DailyMemoryStore(db)
        store.putSource("A", JSONObject().put("id", "s").put("author", "legacy_record").put("chat", "history:old")
            .put("message", 0).put("generation", 1).put("variant", 0).put("at", 0).put("start", 0).put("text", "过桥带票据"))
        db.execSQL("INSERT INTO dm_point VALUES('A','s','p',0,5,'过桥带票据','old',1,'op')")
        assertNull(choose(100, "蓝伞"))
        assertNull(choose(now, "薄荷"))
        assertEquals("old", choose(now, "蓝伞")?.getString("uuid"))
        assertEquals(0L, index.row("A", "old")!!.getLong("source_at"))
    }

    @Test fun boundedVectorContinuationRechecksLeadersAndNeverSharesAWindow(): Unit = runBlocking {
        save("first", "灯塔", "船舶", 5, vector)
        db.execSQL("""INSERT INTO dm_search(actor,uuid,version,title,body,tags,kind,at,recorded,model,vector)
            WITH RECURSIVE x(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM x WHERE i<8200)
            SELECT 'A',printf('r%05d',i),1,'花盆','薄荷','[]','fact',1,1,'model',X'000000000000803F' FROM x""")
        db.execSQL("""INSERT INTO dm_record(actor,uuid,version,kind,layer,importance,protected,state,source_at,
            recorded_at,reviewed_day,review_after,title,receipt)
            SELECT actor,uuid,version,kind,2,0.4,0,'uncertain',at,recorded,0,0,title,uuid FROM dm_search WHERE uuid LIKE 'r%'""")
        save("tail", "雨具铺", "靛青色那把", 6, floatArrayOf(0.95f, 0.2f))
        suspend fun search(chat: String): List<String> {
            val result = index.search("A", query, vector, "model", automatic = true, attentionChat = chat)
            assertTrue(result.getInt("semantic_scanned") <= 8192)
            assertFalse(result.getBoolean("semantic_complete"))
            return result.getJSONArray("items").memoryRows().map { it.getString("uuid") }
        }
        assertEquals(listOf("first"), search("one"))
        assertEquals(listOf("first"), search("two"))
        var rows = search("one")
        for (i in 1..8) {
            if ("tail" in rows) break
            rows = search("one")
        }
        assertEquals(listOf("first", "tail"), rows)
        db.execSQL("UPDATE dm_search SET version=2 WHERE uuid='first'")
        assertFalse("first" in search("one"))
    }
}
