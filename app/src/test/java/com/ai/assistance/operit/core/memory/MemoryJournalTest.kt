package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.InternalStateFrame
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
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
import java.time.LocalDate
import java.time.ZoneId

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MemoryJournalTest {
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase
    @Before fun open(): Unit = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        database.chatDao().insertChat(ChatEntity(id = "chat", title = "聊天", characterCardId = "a"))
        for (actor in listOf("a", "b")) DailyMemoryStore(db).activate(actor, "Asia/Shanghai", 1)
    }
    @After fun close() = database.close()

    private val journal get() = MemoryJournal(db)
    private val zone = ZoneId.of("America/New_York")
    private val start = LocalDate.parse("2026-03-08").atStartOfDay(zone).toInstant().toEpochMilli()
    private val now = 1_800_000_000_000L
    private fun save(id: String, kind: String = "event", time: Long = start, version: Int = 1, actor: String = "a",
                     state: String = "active", published: Boolean = true, text: String = "下班后去取蓝伞", links: JSONArray = JSONArray()) {
        DailyMemoryIndex(db).put(actor, id, version, id, text, emptyList(), kind, time, now, "model", null, links)
        if (published) DailyMemoryStore(db).registerRecord(actor, id, version, JSONObject().put("kind", kind)
            .put("layer", 1).put("state", state).put("protected", false).put("importance", 0.5)
            .put("title", id), time, "op:$id", now)
    }

    private fun page(filter: String = "all", section: String = "all", day: String? = null, offset: Int = 0,
                     query: String = "") = journal.page("a", query, "latest", filter, offset, section, day, zone)
    private fun JSONObject.rows() = getJSONArray("items").memoryRows()
    private fun List<JSONObject>.ids() = map { it.getString("uuid") }

    @Test fun dayIncludesOnlyPublishedHeadsAndUsesActualDayLength() {
        save("pre", time = start - 1)
        save("open", "commitment")
        save("settled", "account", start + 23 * 3600000L - 1, state = "resolved")
        save("next", time = start + 23 * 3600000L)
        save("no-date", time = 0)
        save("other", actor = "b")
        save("pending", published = false)
        assertEquals(listOf("open", "settled"), page(day = "2026-03-08").rows().ids())
        assertEquals(listOf("no-date"), page("undated").rows().ids())
        assertEquals(listOf("open"), page("active", "ledger").rows().ids())
        assertEquals(listOf("settled"), page("resolved", "ledger").rows().ids())
        assertTrue(page(query = "' OR 1=1 --").rows().isEmpty())
        assertThrows(IllegalStateException::class.java) { page("all OR 1=1") }
        assertEquals(0, DailyMemoryStore(db).effectiveDays("a"))
        assertTrue(MemoryTurnLedger(db).page("a").isEmpty())
    }

    @Test fun stablePageBoundaryAndNoStalePublication() {
        repeat(13) { save(it.toString().padStart(2, '0')) }
        val first = page()
        assertEquals(12, first.getInt("next_offset"))
        assertEquals(12, first.rows().size)
        assertEquals(listOf("12"), page(offset = 12).rows().ids())
        save("12", version = 2, published = false)
        assertTrue(page().isNull("next_offset"))
    }

    @Test fun turningFromM1AfterSyncFindsM0OnceAndBackRetracesThePage() {
        assertMove("M", 13)
    }

    @Test fun turningFromQ2AfterSyncFindsQ0WithoutRepeatingQ2() {
        assertMove("q", 14)
    }

    private fun assertMove(prefix: String, size: Int) {
        repeat(size) { n ->
            save(prefix + n)
            db.execSQL("UPDATE dm_record SET recorded_at=? WHERE actor='a' AND uuid=?", arrayOf<Any>(n + 1, prefix + n))
        }
        val window = MemoryJournal.Window()
        fun read(offset: Int, actor: String = "a", filter: String = "all") =
            journal.page(actor, "", "latest", filter, offset, "all", null, zone, window).rows().ids()
        val first = read(0)
        assertEquals(prefix + (size - 12), first.last())
        db.execSQL("UPDATE dm_record SET recorded_at=1600 WHERE actor='a' AND uuid=?", arrayOf<Any>(prefix + 0))
        val next = read(12)
        assertEquals(prefix + 0, next.first())
        assertEquals(size, (first + next).size)
        assertEquals(size, (first + next).distinct().size)
        assertEquals(first, read(0))
        assertEquals(next, read(12))
        assertEquals(prefix + 0, page().rows().ids().first())
        assertThrows(IllegalArgumentException::class.java) { read(12, actor = "b") }
        assertThrows(IllegalArgumentException::class.java) { read(12, filter = "active") }
        save(prefix + 0, version = 2, published = false)
        assertFalse(prefix + 0 in read(12))
    }

    private fun proof(id: String, author: String, offset: Int, chat: String = "chat"): JSONObject {
        save(id)
        val point = DailyMemoryContract.Point(id, offset, "带票据")
        DailyMemoryStore(db).putSource("a", JSONObject().put("id", id).put("chat", chat).put("message", 1)
            .put("generation", 1).put("variant", 0).put("author", author).put("at", start).put("start", 0)
            .put("text", "🌂带票据，记得带票据"))
        db.execSQL("INSERT INTO dm_point(actor,source,point,start,end,quote,uuid,version,receipt) VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>("a", id, point.id, offset, offset + 3, point.quote, id, 1, "op:$id"))
        return point.json()
    }

    @Test fun exactPrivateUserQuoteIsNeverInferredFromAnOldRevisionOrImportedText() {
        val point = proof("private", "user", 2)
        proof("wrong-offset", "user", 1)
        proof("elsewhere", "user", 2, "missing")
        proof("migration", "legacy_record", 2, "history:migration")
        proof("reply", "assistant", 2)
        val rows = page().rows()
        assertEquals(listOf("private"), rows.filter { it.has("verified_quote") }.ids())
        assertEquals(listOf("migration"), page("legacy").rows().ids())
        assertTrue(requireNotNull(journal.proof("a", point)).getBoolean("verified_user"))
        assertNull(journal.proof("b", point))
        assertNull(journal.proof("a", point.put("start", 1)))
        save("private", version = 2)
        assertTrue(page().rows().none { it.has("verified_quote") })
        assertTrue(DailyMemoryIndex(db).detail("a", "private", 0, true).getJSONArray("evidence").length() == 0)
        assertEquals(1, DailyMemoryIndex(db).detail("a", "private", 0).getJSONArray("evidence").length())
    }

    @Test fun historicalEvidenceCannotHideTheOnlyCurrentCitationBeforeTheFourKeyLimit() {
        save("伞店", version = 2)
        repeat(5) { i ->
            val point = if (i < 4) "old-$i" else "today"
            db.execSQL("INSERT INTO dm_point(actor,source,point,start,end,quote,uuid,version,receipt) VALUES(?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>("a", "s-$i", point, 0, 2, "蓝伞", "伞店", if (i < 4) 1 else 2, "op-$i"))
        }
        val current = requireNotNull(DailyMemoryIndex(db).row("a", "伞店"))
        val evidence = AttentionReader(db).material("a", current, "related", "相关", 88).getJSONArray("evidence_keys")
        assertEquals(1, evidence.length())
        assertEquals("daily-point:today", evidence.getString(0))
        assertEquals(5, DailyMemoryIndex(db).detail("a", "伞店", 0).getJSONArray("evidence").length())
    }

    @Test fun explicitReadAfterSearchAnchorsOnlyItsStoryAndRereadsCorrections() {
        save("花盆")
        save("蓝伞")
        val ledger = MemoryTurnLedger(db)
        val reader = AttentionReader(db)
        fun read(id: String, action: String) = JSONObject().put("uuid", id).put("title", id).put("lane", "active")
            .put("revision", 1).put("why", action).put("tokens", 1).toString()
        val search = listOf(read("花盆", "search"), read("蓝伞", "search"))
        val frame = InternalStateFrame("first", "a", "chat", 1, now, emptySet(), emptyMap(), 0, dailyMemory = true, memoryReads = search)
        ledger.provided(frame)
        fun resume(text: String) = reader.resume("a", "chat", text, now + 1)
        assertEquals(listOf("花盆", "蓝伞"), resume("然后呢").ids())
        ledger.provided(frame.copy(memoryReads = search + read("花盆", "get") + read("蓝伞", "get")))
        assertEquals(listOf("蓝伞"), resume("然后呢").ids())
        assertEquals("花盆", resume("刚才那盆花盆还没说完").ids().first())
        save("蓝伞", version = 2, text = "已改到五点")
        save("取回", links = JSONArray().put(JSONObject().put("type", "updates").put("target_uuid", "蓝伞").put("description", "有进展")))
        val story = resume("后来呢")
        assertEquals(listOf("蓝伞", "取回"), story.ids())
        assertEquals("已改到五点", story.first().getString("text"))
        assertTrue(reader.resume("a", "other", "然后呢", now + 1).isEmpty())
        assertTrue(reader.resume("b", "chat", "然后呢", now + 1).isEmpty())
        assertTrue(reader.resume("a", "chat", "然后呢", now + NaturalMemory.DAY + 1).isEmpty())
    }
}
