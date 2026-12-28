package com.ai.assistance.operit.core.memory

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.MessageEntity
import kotlinx.coroutines.runBlocking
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
class GroupMemorySelectionTest {
    private lateinit var database: AppDatabase
    private val db get() = database.openHelper.writableDatabase
    private val selected = (1..5).map { ChatMessage("user", " 🌂 桥边的蓝伞 $it ", 1000L + it) }

    @Before fun open(): Unit = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        DailyMemoryStore.install(db)
        database.chatDao().insertChat(ChatEntity(id = "chat", title = "群聊", characterGroupId = "g"))
        for (actor in listOf("A", "B")) DailyMemoryStore(db).activate(actor, "Asia/Shanghai", 1)
        selected.forEachIndexed { i, m ->
            database.messageDao().insertMessage(MessageEntity(
                chatId = "chat", sender = m.sender, timestamp = m.timestamp, content = m.content, orderIndex = i
            ))
        }
    }

    @After fun close() = database.close()

    private fun collect(messages: List<ChatMessage>, group: String = "g") =
        GroupMemorySelection(db).collect("A", group, "chat", messages)

    private fun count(sql: String) = db.query(sql).use { check(it.moveToFirst()); it.getInt(0) }

    @Test fun onlyTheChosenMemberGetsTheExactGroupSourcesOnce() {
        assertEquals(0, count("SELECT count(*) FROM dm_dirty WHERE actor='A'"))
        assertEquals(5, collect(selected))
        assertEquals(0, collect(selected))
        assertEquals(5, count("SELECT count(*) FROM dm_source WHERE actor='A' AND author='group_user' AND status='pending'"))
        assertEquals(0, count("SELECT count(*) FROM dm_source WHERE actor='B' OR author='user'"))
        db.query("SELECT text FROM dm_source ORDER BY at").use { c ->
            for (message in selected) { assertTrue(c.moveToNext()); assertEquals(message.content, c.getString(0)) }
        }
    }

    @Test fun staleFifthMessageOrWrongGroupCannotPartiallySubmit() {
        assertThrows(IllegalArgumentException::class.java) { collect(selected, "other") }
        assertThrows(IllegalArgumentException::class.java) {
            collect(selected.dropLast(1) + selected.last().copy(content = "发言已改"))
        }
        assertEquals(0, count("SELECT count(*) FROM dm_source"))
        assertEquals(5, collect(selected))
    }
}
