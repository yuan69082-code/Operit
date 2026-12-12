package com.ai.assistance.operit.core.companion

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.core.tasks.TaskBoard
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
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
import java.util.UUID

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DecisionCaptureTest {
    private val actor = UUID.randomUUID().toString()
    private val now = System.currentTimeMillis()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var room: AppDatabase
    private val db get() = room.openHelper.writableDatabase
    private val board get() = TaskBoard(app, "role:$actor", false)
    private val user = "你还在想什么？"
    private val quote = "我决定明晚研究月亮。"

    @Before fun open(): Unit = runBlocking {
        room = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        room.chatDao().insertChat(ChatEntity(id = "chat", title = "自己", characterCardId = actor))
        CompanionStore(app).preferences.edit().putBoolean("internal_state:$actor", true).commit()
        message(0, user, "user")
    }

    @After fun close() = room.close()

    private suspend fun message(offset: Int, body: String, sender: String = "ai", finish: Long = now + offset) =
        room.messageDao().insertMessage(MessageEntity(chatId = "chat", timestamp = now + offset, orderIndex = offset,
            sender = sender, content = body, sentAt = now, completedAt = finish))

    private fun turn(offset: Int) = requireNotNull(DecisionTurn.read(db, actor, "chat", now + offset))

    @Test fun noTaskFromCasualChatQuotedExamplesNegationsOrUnsupportedLabels() {
        for (text in listOf("我想你了。", "我想吃饭。", "我决定以后不看这本书。", "我决定明天不去爬山。",
            "如果有空，我决定研究月亮。", "我决定研究月亮。开玩笑的。", "他说：我决定研究月亮。",
            "“我决定研究月亮。”", "我建议你研究月亮。", "我决定研究月亮。算了。")) {
            assertNull(text, DecisionEvidence.signal(user, text, emptyList()))
            assertNull(text, DecisionEvidence.signal(user, text, emptyList(), "decision", text))
        }
        assertNull(DecisionEvidence.signal("帮我写一句台词", quote, emptyList()))
        assertNull(DecisionEvidence.signal(user, "要是有空，$quote", emptyList(), "decision", quote))
        assertNull(DecisionEvidence.signal(user, quote, listOf("我改主意了，不想学了。")))
        assertEquals("uncertain", DecisionEvidence.signal(user, "我明晚想听一遍。", emptyList())?.kind)
        assertEquals("uncertain", DecisionEvidence.signal(user, "如果有空，也许可以学一下。", emptyList(),
            "uncertain", "如果有空，也许可以学一下。")?.kind)
    }

    @Test fun sameTurnBubblesAreOneDecisionAndExplicitWithdrawalDoesNotResurrectIt(): Unit = runBlocking {
        // A local decision still works when daily collection has never been configured.
        message(1, "有道理。$quote<operit_state_report>我决定看电影。</operit_state_report>", finish = now + 2)
        message(2, "明天再聊。")
        val group = turn(2)
        assertEquals(2, group.parts.size)
        repeat(2) { DecisionCapture.apply(app, actor, group, null, null) }
        val task = board.list().single()
        assertEquals("open", task.getString("status"))
        assertFalse(task.has("dispatch"))
        assertTrue(task.getString("title").contains("明晚"))
        assertEquals(now + 1, task.getJSONObject("chat_capture").getLong("at"))
        assertEquals(quote, task.getJSONObject("chat_capture").getString("quote"))
        message(3, "我决定不再研究月亮了。")
        DecisionCapture.apply(app, actor, turn(3), null, null)
        DecisionCapture.apply(app, actor, turn(1), "decision", quote)
        assertEquals("paused", board.list().single().getString("status"))
        assertEquals(2, board.list().single().getInt("version"))
    }

    @Test fun aLaterBubbleCanRetractAndAnUnfinishedOrForeignReplyCannotQualify(): Unit = runBlocking {
        message(1, quote, finish = now + 2)
        message(2, "算了，还是先放下。")
        DecisionCapture.apply(app, actor, turn(2), null, null)
        assertTrue(board.list().isEmpty())
        message(3, quote, finish = 0L)
        assertNull(DecisionTurn.read(db, actor, "chat", now + 3))
        assertNull(DecisionTurn.read(db, "other", "chat", now + 2))
    }

    @Test fun savedTasksAndExistingPlansAreNotDuplicated(): Unit = runBlocking {
        val manual = board.save(actor, null, JSONObject().put("title", "研究月亮"), setOf(actor))
        message(1, quote)
        DecisionCapture.apply(app, actor, turn(1), null, null)
        CompanionStore(app).activityWrite(actor, "private_time_plan", "plan", "private") {
            JSONObject().put("id", "plan").put("parent", "private").put("purpose", "明天学弹钢琴")
        }
        message(2, "我决定明天学弹钢琴。")
        DecisionCapture.apply(app, actor, turn(2), null, null)
        message(3, "我不再研究月亮了。")
        DecisionCapture.apply(app, actor, turn(3), null, null)
        assertEquals(manual.getString("id"), board.list().single().getString("id"))
        assertEquals("open", board.list().single().getString("status"))
    }

    @Test fun pendingSubmissionBlocksOnlyTheSameMatter(): Unit = runBlocking {
        fun arg(name: String, value: String) = JSONObject().put("name", name).put("value", value)
        CompanionStore(app).actionWrite(actor, "operation") {
            val parameters = JSONArray().put(arg("action", "schedule")).put(arg("purpose", "研究月亮"))
            JSONObject().put("id", "operation").put("owner", actor).put("parent", "private")
                .put("version", 1).put("at", now).put("source_chat", "chat").put("status", "requested")
                .put("request", JSONObject().put("tool", "companion_explore").put("parameters", parameters))
        }
        message(1, quote)
        DecisionCapture.apply(app, actor, turn(1), null, null)
        assertTrue(board.list().isEmpty())
        message(2, "我决定明天学弹钢琴。")
        DecisionCapture.apply(app, actor, turn(2), null, null)
        assertTrue(board.list().single().getString("title").contains("学弹钢琴"))
    }

    @Test fun realCollectorTagsRequireLocalCompletionAndAnUnchangedSelectedGeneration(): Unit = runBlocking {
        val memory = DailyMemoryStore(db)
        memory.activate(actor, "Asia/Shanghai", now)
        val interest = "这段旋律挺特别。"
        val decision = "我打算明晚仔细听完第二段。"
        message(1, interest + decision)
        val group = turn(1)
        val part = group.message
        val source = JSONObject().put("id", "point").put("message", part.id).put("generation", part.generation)
            .put("chat", "chat").put("variant", 0).put("author", "ai").put("at", now + 1)
            .put("start", 0).put("text", part.raw)
        memory.putSource(actor, source)
        val batch = requireNotNull(memory.nextBatch(actor, now + 10)).getString("id")
        fun draft(kind: String, tag: String, literal: String) = JSONObject().put("title", tag).put("text", literal)
            .put("kind", kind).put("tags", JSONArray().put(tag))
            .put("evidence", JSONArray().put(JSONObject().put("source", "point").put("quote", literal)))
        val events = JSONArray().put(draft("self_experience", "本人兴趣", interest))
            .put(draft("commitment", "本人决定", decision))
        val result = memory.collect(actor, batch, JSONObject().put("events", events).put("empty_sources", JSONArray()))
        fun replay() = DecisionCapture.applyBatch(app, actor, db, batch, result.getInt("draft_count"))
        replay()
        assertTrue(board.list().isEmpty())
        assertTrue(CompanionStore(app).activityPage(actor, "thought", "sink", 0).isEmpty())
        group.markLocal(db, actor)
        DecisionCapture.apply(app, actor, group, null, null)
        assertTrue(board.list().isEmpty())
        assertEquals("uncertain", CompanionStore(app).activityPage(actor, "thought", "sink", 0).single().getString("interest_kind"))
        repeat(2) { replay() }
        val task = board.list().single()
        assertEquals(decision, task.getJSONObject("chat_capture").getString("quote"))
        assertEquals(task.getString("id"), CompanionStore(app).activityPage(actor, "thought", "drop", 0).single().getString("superseded_by_task"))
        val thought = CompanionStore(app).activityPage(actor, "thought", "sink", 0).single()
        assertEquals("interest", thought.getString("interest_kind"))
        assertEquals(interest, thought.getJSONObject("chat_capture").getString("quote"))
        db.execSQL("UPDATE messages SET content='我改主意了。' WHERE messageId=?", arrayOf<Any>(part.id))
        assertFalse(turn(1).message.verifies(source))
    }
}
