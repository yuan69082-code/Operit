package com.ai.assistance.operit.data.sync

import android.app.Application
import androidx.room.Room
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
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

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CloudSummaryYearTest {
    private lateinit var room: AppDatabase
    private val db get() = room.openHelper.writableDatabase
    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }
    @After fun close() = room.close()
    private fun insert(text: String) = runBlocking {
        room.chatDao().insertChat(ChatEntity(id = "chat", title = "synthetic", characterCardId = "role"))
        room.messageDao().insertMessage(MessageEntity(chatId = "chat", sender = "summary", content = text,
            timestamp = 10, orderIndex = 0))
    }

    private val store by lazy { CloudSyncStore(db) }
    private val old = "6月23号见面。"
    private val fixed = "2026年6月23号见面。"
    private fun seed(text: String): CloudSyncStore.Pending {
        store.install()
        insert(text)
        db.execSQL("CREATE TABLE IF NOT EXISTS dm_summary(chat TEXT,at INTEGER,source_start INTEGER,digest TEXT,PRIMARY KEY(chat,at))")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS dm_summary_changed AFTER UPDATE OF content ON messages WHEN OLD.content IS NOT NEW.content BEGIN DELETE FROM dm_summary WHERE chat=OLD.chatId AND at=OLD.timestamp; END")
        db.execSQL("INSERT INTO dm_summary VALUES('chat',10,3,?)", arrayOf<Any>(signature(text)))
        store.bind("role", "subject", "device")
        val chat = checkNotNull(store.prepare())
        ack(chat, "applied", record(chat, 1))
        return checkNotNull(store.prepare())
    }

    private fun ack(p: CloudSyncStore.Pending, status: String, row: JSONObject) {
        store.acknowledge(p, JSONObject().put("id", p.operation.getString("id")).put("status", status).put("record", row))
    }
    private fun record(p: CloudSyncStore.Pending, revision: Int, text: String? = null): JSONObject {
        val value = JSONObject(p.operation.getJSONObject("payload").toString())
        if (text != null) value.put("content", text)
        return JSONObject().put("kind", p.operation.getString("kind")).put("key", p.operation.getString("key"))
            .put("payload", value).put("revision", revision)
    }
    private fun receive(row: JSONObject) = store.receive(JSONObject().put("records", JSONArray().put(row))
        .put("cursor", row.getLong("revision")))
    private fun cell(sql: String) = db.query(sql).use { if (it.moveToFirst()) it.getString(0) else null }
    private fun assertBody(text: String) {
        assertEquals(text, cell("SELECT content FROM messages"))
        assertEquals(signature(text), cell("SELECT digest FROM dm_summary WHERE source_start=3"))
    }

    @Test fun staleSeedRequiresExplicitChoiceAndKeepsSourceOnUndo() {
        val p = seed(fixed)
        ack(p, "seed_conflict", record(p, 2, old))
        assertBody(fixed)
        assertEquals(1, store.conflicts().size)
        assertNull(store.prepare())
        store.resolve("message", "chat:10", false)
        assertBody(old)
        assertTrue(store.conflicts().isEmpty())
        assertNull(store.prepare())
    }

    @Test fun forwardCorrectionThenStalePullKeepsLiveBodyUntilResolved() {
        val p = seed(old)
        ack(p, "applied", record(p, 2))
        receive(record(p, 3, fixed))
        assertBody(fixed)
        assertNull(store.prepare())
        receive(record(p, 4))
        assertBody(fixed)
        assertEquals(4L, store.cursor())
        assertEquals(1, store.conflicts().size)
        assertNull(store.prepare())
        store.resolve("message", "chat:10", true)
        val chosen = checkNotNull(store.prepare()).operation
        assertEquals(4L, chosen.getLong("base"))
        assertEquals(fixed, chosen.getJSONObject("payload").getString("content"))
    }

    @Test fun narrativeChangesRemainOrdinaryEditsAndCannotInheritSource() {
        val p = seed(fixed)
        ack(p, "applied", record(p, 2))
        receive(record(p, 3, old + "另一件事。"))
        assertTrue(store.conflicts().isEmpty())
        assertEquals(old + "另一件事。", cell("SELECT content FROM messages"))
        assertNull(cell("SELECT digest FROM dm_summary"))
    }
}
