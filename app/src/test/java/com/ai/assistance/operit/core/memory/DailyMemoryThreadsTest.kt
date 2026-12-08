package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.MessageEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.OffsetDateTime

@RunWith(OperitStorageTestRunner::class)
@Config(sdk=[28],application=Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryThreadsTest {
    private lateinit var database: AppDatabase
    private lateinit var store: DailyMemoryStore
    private lateinit var threads: DailyMemoryThreads
    private val db get()=database.openHelper.writableDatabase
    private fun at(s: String)=OffsetDateTime.parse(s).toInstant().toEpochMilli()
    private val midnight=at("2026-12-09T00:00:00+08:00")
    @Before fun open(): Unit=runBlocking {
        database=Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(),AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(db); store=DailyMemoryStore(db); threads=DailyMemoryThreads(db)
        database.chatDao().insertChat(ChatEntity(id="chat",title="chat",characterCardId="a"))
        store.activate("a","Asia/Shanghai",midnight)
        for((id,time) in listOf("before" to midnight-60_000,"after" to midnight+9*60_000)) store.putSource("a",JSONObject().put("id",id).put("chat","chat").put("message",1).put("generation",1).put("variant",0).put("author","user").put("at",time).put("start",0).put("text","预算还要接着讨论"))
    }
    @After fun close()=database.close()
    private fun data(version: Int,source: String,state: String="open")=JSONObject().put("expected_version",version).put("title","七天预算").put("summary","先核对前后两段再续聊").put("kind","conversation").put("state",state).put("horizon","short").put("review_date","2026-12-09").put("carry_today",true).put("state_refs",JSONArray()).put("source_ids",JSONArray().put(source)).put("draft_ids",JSONArray()).put("reason","用户明确说接着聊")
    private fun save(id: String,input: JSONObject) {
        threads.receive("a",threads.validate("a",id,input,midnight+10*60_000).put("sources",JSONArray()))
    }
    @Test fun crossingDatesUsesOneVersionedThreadWithoutChangingOriginalDays() {
        save("budget",data(0,"before")); save("budget",data(1,"after","ready"))
        assertEquals(2,threads.get("a","budget",0).getJSONArray("references").length())
        assertEquals("2026-12-08",store.source("a","before").getString("day"))
        assertEquals("2026-12-09",store.source("a","after").getString("day"))
        assertEquals(1,threads.list("a").getJSONArray("items").length())
        assertEquals(0,store.effectiveDays("a"))
        assertThrows(IllegalArgumentException::class.java) { threads.validate("a","budget",data(0,"after"),midnight) }
        db.query("SELECT version FROM dm_thread_history WHERE actor='a' AND id='budget'").use { assertTrue(it.moveToFirst()); assertEquals(1,it.getInt(0)) }
        assertThrows(IllegalArgumentException::class.java) { threads.get("b","budget",0) }
    }
    @Test fun carryExpiresButTheUnresolvedSituationDoesNotDisappearOrAutoComplete() {
        repeat(5) { save("card-$it",data(0,"before").put("kind","affair").put("horizon","long")) }
        assertEquals(3,threads.carry("a",midnight+60_000).getJSONArray("items").length())
        assertEquals(0,threads.carry("a",midnight+86_400_000).getJSONArray("items").length())
        repeat(3) { assertNotNull(threads.next("a","chat",midnight+20*86_400_000L)) }
        assertNull(threads.next("a","chat",midnight+20*86_400_000L))
        assertEquals(5,threads.list("a").getJSONArray("items").length())
        assertEquals(0,store.effectiveDays("a"))
    }
    @Test fun rollingWindowKeepsMidnightConversationAndOnlyBoundedBoundaryTurns(): Unit=runBlocking {
        val cut=midnight-86_400_000L
        val times=listOf(cut-40*60_000,cut-8*60_000,cut-2*60_000,cut+60_000,midnight-2*60_000,midnight+60_000)
        times.forEachIndexed { index,time -> database.messageDao().insertMessage(MessageEntity(chatId="chat",sender="user",content="片段$index",timestamp=time,orderIndex=index)) }
        val context=DailyMemoryContext(db)
        assertEquals(cut-8*60_000,context.boundary("chat",midnight))
        val rows=times.map { ChatMessage(sender="user",content="保留原话",timestamp=it) }
        val result=context.filter("chat",rows,context.boundary("chat",midnight+60_000))
        assertFalse(result.any { it.timestamp==times.first() }); assertTrue(result.any { it.timestamp==midnight-2*60_000 })
        assertEquals(midnight+86_400_000L,context.boundary("chat",midnight+2*86_400_000L))
    }
}
