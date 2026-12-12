package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.InternalStateFrame
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ToolResult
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
class MemoryAttentionTest {
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase
    private val store get() = DailyMemoryStore(db)
    private val index get() = DailyMemoryIndex(db)
    private val reader get() = AttentionReader(db)
    private val ledger get() = MemoryTurnLedger(db)
    private val now = 1_800_000_000_000L

    @Before fun open(): Unit = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        database.chatDao().insertChat(ChatEntity(id = "chat", title = "聊天", characterCardId = "a"))
        for (actor in listOf("a", "b")) store.activate(actor, "Asia/Shanghai", 1)
    }
    @After fun close() = database.close()

    private fun put(id: String, title: String, body: String = title, v: Int = 1, time: Long = 10,
                    kind: String = "event", target: String? = null, relation: String = "about",
                    tags: List<String> = emptyList(), publish: Boolean = true) {
        val links = JSONArray()
        if (target != null) links.put(JSONObject().put("target_uuid", target).put("type", relation).put("description", title))
        index.put("a", id, v, title, body, tags, kind, time, 100, "model", null, links)
        if (publish) store.registerRecord("a", id, v, JSONObject().put("title", title).put("kind", kind).put("layer", 1)
            .put("importance", 0.85).put("protected", false).put("state", "active"), time, "op:$id:$v", 100)
    }
    private fun frame(offset: Long, uuid: String? = null, lane: String = "related"): InternalStateFrame {
        val materials = if (uuid == null) emptyMap() else {
            val row = reader.material("a", requireNotNull(index.row("a", uuid)), lane, "触发原因", 60)
            assertEquals("retrieved", row.getString("status"))
            assertTrue(row.getBoolean("not_new_occurrence"))
            mapOf(row.getString("id") to row.toString())
        }
        return InternalStateFrame("f:$offset", "a", "chat", 1, now + offset, emptySet(), emptyMap(), 0,
            materialSources = materials, dailyMemory = true)
    }

    @Test fun dossierKeepsSeparateNamesAndBranchesAndOnlyAcknowledgedHeads(): Unit = runBlocking {
        put("milk", "牛奶", kind = "object", tags = listOf("奶奶暗号"))
        put("different", "牛奶", kind = "object")
        put("branch", "身体反应", kind = "topic", target = "milk", relation = "part_of")
        put("episode", "那次早餐", target = "branch")
        put("progress", "这次没事", target = "milk", relation = "updates", time = 20)
        put("newer", "一起购物", target = "milk", time = 30)
        put("pending", "整理中", target = "milk", relation = "updates", time = 40, publish = false)
        val stories = DailyMemoryStory(db)
        val page = stories.page("a", "milk", 0, 1)
        assertEquals(3, page.getInt("related_count"))
        assertEquals("progress", page.getString("latest_update"))
        assertEquals(1, page.getInt("next_offset"))
        assertEquals("newer", page.getJSONArray("items").getJSONObject(0).getString("uuid"))
        assertEquals(0, stories.page("a", "different", 0).getInt("related_count"))
        val branch = stories.page("a", "branch", 0).getJSONArray("items").memoryRows()
        assertEquals(setOf("milk", "episode"), branch.map { it.getString("uuid") }.toSet())
        assertThrows(IllegalArgumentException::class.java) { stories.page("b", "milk", 0) }
        val alias = index.search("a", "奶奶暗号", automatic = true).getJSONArray("items")
        assertEquals("milk", alias.getJSONObject(0).getString("uuid"))
        assertEquals(1, alias.length())
        put("progress", "核实中", v = 2, time = 20, publish = false)
        assertTrue(stories.page("a", "milk", 0).isNull("latest_update"))
    }

    @Test fun followUpUsesCurrentHeadSwitchesTopicAndHonorsPrivateBoundaries() {
        put("milk", "牛奶", "原理解")
        ledger.provided(frame(0, "milk"))
        put("milk", "牛奶", "已纠正", v = 2)
        put("update", "后续进展", target = "milk", relation = "updates", time = 50)
        val follow = reader.resume("a", "chat", "那后来呢？", now + 1)
        assertEquals(listOf("milk", "update"), follow.map { it.getString("uuid") })
        assertEquals("已纠正", follow[0].getString("text"))
        assertTrue(follow[0].getJSONObject("continuation").getBoolean("more_to_check"))
        assertTrue(reader.resume("a", "other", "后来呢", now + 1).isEmpty())
        assertTrue(reader.resume("b", "chat", "后来呢", now + 1).isEmpty())
        ledger.provided(frame(2))
        assertTrue(reader.resume("a", "chat", "那后来呢", now + 3).isEmpty())
        val back = "哦对，刚才那个牛奶还没说完"
        assertEquals("milk", reader.resume("a", "chat", back, now + 3).first().getString("uuid"))
        assertTrue(reader.resume("a", "chat", back, now + NaturalMemory.DAY + 9).isEmpty())
        assertEquals(0, store.effectiveDays("a"))
    }

    @Test fun spontaneousReadsAreLocalCooldownOnlyStartsOnDeliveryAndNeverBlocksDirectLookup() {
        put("rain", "雨夜", "我自己写的文章", kind = "self_experience")
        val words = NaturalMemory.cues(JSONObject(), "chat", "下雨了")
        fun choose(at: Long) = NaturalMemory(db).choose("a", at, words, emptySet(), Random(7), "relevant")
        assertEquals("rain", choose(now)?.getString("uuid"))
        assertEquals("rain", choose(now)?.getString("uuid"))
        assertTrue(ledger.canSurface("a", now))
        val turn = frame(0, "rain", "natural")
        ledger.provided(turn)
        ledger.provided(turn)
        assertEquals(1, ledger.page("a").size)
        assertFalse(ledger.canSurface("a", now + 1))
        assertTrue(ledger.canSurface("b", now + 1))
        assertTrue(ledger.canSurface("a", now + NaturalMemory.PAUSE))
        assertNull(choose(now + NaturalMemory.PAUSE))
        assertNotNull(choose(now + NaturalMemory.REPEAT + 1))
        assertEquals("雨夜", index.detail("a", "rain", 0).getString("title"))
        assertTrue(reader.resume("a", "chat", "然后呢", now + 2).isEmpty())
        assertEquals(0, store.effectiveDays("a"))
    }

    @Test fun onlyVerifiedToolReturnsAndVisibleWordsCount() {
        put("milk", "牛奶")
        val text = index.detail("a", "milk", 0).toString()
        val get = ToolResult("companion_memory", true, StringResultData(text), memoryReadAction = "get")
        assertTrue(MemoryToolTrace.reads(listOf(get), text.take(10)).isEmpty())
        assertTrue(MemoryToolTrace.reads(listOf(get.copy(success = false), get.copy(memoryReadAction = "save"),
            get.copy(memoryReadAction = null), get.copy(executionStatus = "partial")), text).isEmpty())
        val reads = MemoryToolTrace.reads(listOf(get), text)
        assertEquals(1, reads.size)
        val turn = frame(0, "milk").copy(materialDecisions = listOf(
            JSONObject().put("type", "memory_record").put("reason", "duplicate_of:old").put("selected", false).toString()))
        ledger.provided(turn)
        ledger.provided(turn.copy(materialSources = emptyMap(), memoryReads = reads))
        ledger.answer(turn, "说过的话<operit_state_report>不可见</operit_state_report>")
        val receipt = ledger.page("a").single()
        assertEquals("说过的话", receipt.getString("reply"))
        assertEquals(1, receipt.getInt("duplicates"))
        assertEquals(listOf("related", "active"), receipt.getJSONArray("rows").memoryRows().map { it.getString("lane") })
        assertTrue(receipt.getLong("tokens") > 0 && receipt.getLong("tool_tokens") > 0)
        assertTrue(ledger.page("b").isEmpty())
        db.execSQL("DELETE FROM chats WHERE id='chat'")
        assertTrue(ledger.recent("a", "chat", now + 2).isEmpty())
    }

    @Test fun bothGuidesAreAvailableWithoutAWriteOrFullContract(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val read = DailyMemoryTool.execute(app, "a", "chat", "contract", "read", JSONObject(), 0)
        val write = DailyMemoryTool.execute(app, "a", "chat", "contract", "write", JSONObject(), 0)
        assertTrue(read.getString("guide").contains("continuation.last_read"))
        assertTrue(write.getString("guide").contains("expected_version"))
        assertTrue(write.getString("guide").contains("operation_id"))
        assertFalse(read.has("save"))
        assertTrue(DailyMemoryTool.contract().getString("actions").contains("|story|"))
        assertEquals(0, store.effectiveDays("a"))
    }

    @Test fun conversationNoiseAndInjectedHistoryAreNotQueries() {
        val plain = MemoryAttention.clean("嗯嗯~<attachment id=\"message_insert_extra_bundle_5\">牛奶</attachment>")
        assertFalse(MemoryAttention.shouldSearch(plain))
        assertFalse(MemoryAttention.shouldSearch("好的呀！"))
        assertTrue(MemoryAttention.follow("那后来呢？"))
        assertTrue(MemoryAttention.shouldSearch("你还记得我以前为什么不喝牛奶吗？"))
        assertTrue("牛奶" in MemoryAttention.terms("你还记得我以前为什么不喝牛奶吗？"))
        assertFalse(MemoryAttention.regular("<image src=\"1\"/>"))
    }
}
