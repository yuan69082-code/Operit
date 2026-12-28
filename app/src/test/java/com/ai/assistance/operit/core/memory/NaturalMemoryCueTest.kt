package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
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
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.random.Random

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NaturalMemoryCueTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase

    @Before fun open() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        DailyMemoryStore(db).activate("a", zone.id, 1)
    }

    @After fun close() = database.close()

    private fun cues(input: String) = NaturalMemory.cues(JSONObject(), "chat", input)

    private fun put(id: String, title: String, at: Long) {
        DailyMemoryIndex(db).put("a", id, 1, title, title, emptyList(), "event", at, at, "model", null, JSONArray())
        DailyMemoryStore(db).registerRecord("a", id, 1, JSONObject().put("title", title)
            .put("kind", "event").put("layer", 1).put("importance", 0.5).put("protected", false)
            .put("state", "active"), at, "op:$id", at)
    }

    private fun choose(input: String, now: Long) =
        NaturalMemory(db).choose("a", now, cues(input), emptySet(), Random(7), "relevant")

    @Test fun weatherWordsAreNotSubstringsOfUnrelatedWords() {
        for (word in listOf("brain", "train", "terrain", "snowball", "Sunnyvale")) {
            assertFalse(cues(word).values.any { it.contains("天气") })
        }
        put("science", "brain", 1L)
        assertNull(choose("rain", 2 * NaturalMemory.DAY))
        assertEquals("science", choose("brain", 2 * NaturalMemory.DAY)?.getString("uuid"))
    }

    @Test fun weatherMentionsAreDistinctFromBundledConditions() {
        assertEquals("聊天中提到的天气", cues("昨晚没下雨")["下雨"])
        assertEquals("聊天中提到的天气", cues("今天下雨了")["雨夜"])
        assertEquals("聊天中提到的天气", cues("【当前天气】下雪")["下雪"])
        assertEquals("聊天中提到的天气", cues("RAIN")["雨天"])
        assertEquals("聊天中提到的天气", cues("It's raining.")["雨天"])
        assertEquals("聊天中提到的天气", cues("A snowy evening")["snow"])
        assertFalse(cues("今天喝咖啡").values.any { it.contains("天气") })
        val extra = """<attachment id="message_insert_extra_bundle_1">【当前天气】晴天</attachment>"""
        assertEquals("本轮附件中的天气", cues("下班过桥 $extra")["晴天"])
        assertTrue(cues("昨晚没下雨 $extra").values.none { it == "当前天气线索" })
        put("evening", "雨夜", 1L)
        assertEquals("evening", choose("今天下雨了", 2 * NaturalMemory.DAY)?.getString("uuid"))
    }

    @Test fun longDayIsNotAnAnniversaryUntilAnotherCalendarYear() {
        fun at(year: Int, hour: Int, minute: Int) =
            ZonedDateTime.of(year, 11, 3, hour, minute, 0, 0, zone).toInstant().toEpochMilli()
        val time = at(2024, 0, 30)
        val sameDate = at(2024, 23, 45)
        assertEquals(1455L, (sameDate - time) / 60_000)
        put("umbrella", "蓝伞", time)
        assertFalse(requireNotNull(choose("蓝伞", sameDate)).getString("cue").contains("往年同日"))
        assertTrue(requireNotNull(choose("蓝伞", at(2025, 23, 45))).getString("cue").contains("往年同日"))
    }
}
