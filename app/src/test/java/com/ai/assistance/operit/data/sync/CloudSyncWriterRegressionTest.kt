package com.ai.assistance.operit.data.sync

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.withTransaction
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatEntity
import com.ai.assistance.operit.data.model.MessageEntity
import com.ai.assistance.operit.data.model.MessageVariantEntity
import kotlinx.coroutines.runBlocking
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

/** Exercise Room's actual UPDATE OR ABORT writers, not only plain SQL UPDATE. */
@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class CloudSyncWriterRegressionTest {
    private lateinit var database: AppDatabase
    private val name = "sync-writers-${UUID.randomUUID()}.db"
    private val db get() = database.openHelper.writableDatabase
    private val store get() = CloudSyncStore(db)

    @Before fun open() {
        database = Room.databaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java, name)
            .addCallback(AppDatabase.SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build()
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }

    private suspend fun history(): MessageEntity {
        database.chatDao().insertChat(ChatEntity(id = "chat", title = "conversation", characterCardId = "role"))
        val message = MessageEntity(chatId = "chat", sender = "user", content = "original", timestamp = 10, orderIndex = 0)
        return message.copy(messageId = database.messageDao().insertMessage(message))
    }
    private fun enable() { store.install(); store.bind("role", "subject", "device") }
    private fun scalar(sql: String): Long = db.query(sql).use { it.moveToFirst(); it.getLong(0) }
    private fun content(id: Long): String = db.query("SELECT content FROM messages WHERE messageId=?", arrayOf(id)).use { it.moveToFirst(); it.getString(0) }
    private fun acknowledge(pending: CloudSyncStore.Pending, revision: Long) {
        val op = pending.operation
        store.acknowledge(pending, JSONObject().put("id", op.getString("id")).put("status", "applied")
            .put("record", JSONObject().put("kind", op.getString("kind")).put("key", op.getString("key"))
                .put("revision", revision).put("payload", op.get("payload"))))
    }

    @Test fun realRoomSendTimingTokenAndReplyWritesRemainAvailableWithPendingSync() = runBlocking {
        val user = history(); enable()
        val sent = user.copy(sentAt = 50)
        database.messageDao().updateMessage(sent)
        database.messageDao().updateMessage(sent.copy(inputTokens = 12, cachedInputTokens = 8))
        val reply = MessageEntity(chatId = "chat", sender = "ai", content = "first", timestamp = 20, orderIndex = 1)
        val saved = reply.copy(messageId = database.messageDao().insertMessage(reply))
        database.messageDao().updateMessage(saved.copy(content = "streamed reply"))
        database.messageDao().updateMessage(saved.copy(content = "final reply", outputTokens = 24, completedAt = 100))
        val chat = requireNotNull(database.chatDao().getChatById("chat"))
        database.chatDao().updateChats(listOf(chat.copy(title = "renamed")))
        database.chatDao().updateChats(listOf(chat.copy(title = "renamed twice")))
        val variant = MessageVariantEntity(chatId = "chat", messageTimestamp = 20, variantIndex = 1, content = "retry")
        val variantId = database.messageVariantDao().insertVariant(variant)
        database.messageVariantDao().updateVariant(variant.copy(variantId = variantId, content = "retry final"))
        database.messageVariantDao().updateVariant(variant.copy(variantId = variantId, content = "retry final", outputTokens = 9))
        assertEquals("final reply", content(saved.messageId))
        assertEquals(50L, scalar("SELECT sentAt FROM messages WHERE timestamp=10"))
        assertEquals(12L, scalar("SELECT inputTokens FROM messages WHERE timestamp=10"))
        assertEquals(3L, scalar("SELECT generation FROM cloud_sync_dirty WHERE kind='message' AND key='chat:10'"))
        assertEquals(3L, scalar("SELECT generation FROM cloud_sync_dirty WHERE kind='variant'"))
        db.query("SELECT mode FROM cloud_sync_dirty WHERE kind='message' AND key='chat:10'").use {
            assertTrue(it.moveToFirst()); assertEquals("seed", it.getString(0))
        }
        assertEquals(4, store.pendingCount())
    }

    @Test fun openingUpgradedDatabaseRepairsLegacyTriggerWithoutStartingSyncAndPreservesOutbox() = runBlocking {
        val message = history()
        database.messageDao().insertMessage(message.copy(messageId = 0, content = "same-time sibling"))
        enable(); acknowledge(requireNotNull(store.prepare()), 1)
        val pending = requireNotNull(store.prepare())
        store.prepareWire(pending, pending.operation)
        db.execSQL("UPDATE cloud_sync_state SET cursor=17 WHERE id=1")
        // Released +352 definition: deliberately reproduce the user's exact constraint failure.
        db.execSQL("DROP TRIGGER cloud_sync_message_update")
        db.execSQL("""CREATE TRIGGER cloud_sync_message_update AFTER UPDATE ON messages BEGIN
            INSERT OR REPLACE INTO cloud_sync_dirty(kind,key,generation,mode)
            VALUES('message', NEW.chatId || ':' || NEW.timestamp, 2, 'seed'); END""")
        assertThrows(SQLiteConstraintException::class.java) {
            runBlocking { database.messageDao().updateMessage(message.copy(sentAt = 50)) }
        }
        assertEquals(0L, scalar("SELECT sentAt FROM messages WHERE messageId=${message.messageId}"))
        database.close(); open()
        // No worker, transport, credentials or explicit install() call after reopening.
        database.messageDao().updateMessage(message.copy(content = "edited after upgrade", sentAt = 50))
        assertEquals("edited after upgrade", content(message.messageId))
        assertEquals(17L, store.cursor())
        val restored = requireNotNull(store.prepare())
        assertTrue(restored.wireReady)
        assertEquals(pending.operation.toString(), restored.operation.toString())
        assertEquals("device", store.binding()!!.getString("device"))
        acknowledge(restored, 2)
        val next = requireNotNull(store.prepare()).operation.getJSONObject("payload")
        assertEquals("edited after upgrade", next.getString("content"))
        assertEquals("same-time sibling", next.getJSONArray("duplicates").getJSONObject(0).getString("content"))
        assertEquals(2L, scalar("SELECT COUNT(*) FROM messages"))
    }

    @Test fun ordinaryDatabaseOpenDoesNotEnableOrCreateSyncTables() = runBlocking {
        val message = history()
        database.messageDao().updateMessage(message.copy(content = "normal chat"))
        database.close(); open()
        database.messageDao().updateMessage(message.copy(content = "still normal"))
        assertEquals("still normal", content(message.messageId))
        assertEquals(0L, scalar("SELECT COUNT(*) FROM sqlite_master WHERE name LIKE 'cloud_sync_%'"))
    }

    @Test fun failedRoomTransactionRollsBackBothMessageAndExistingDirtyGeneration() = runBlocking {
        val message = history(); enable()
        try {
            database.withTransaction {
                database.messageDao().updateMessage(message.copy(content = "must roll back"))
                throw IllegalStateException("deliberate transaction rollback")
            }
        } catch (expected: IllegalStateException) {
            assertEquals("deliberate transaction rollback", expected.message)
        }
        assertEquals("original", content(message.messageId))
        assertEquals(1L, scalar("SELECT generation FROM cloud_sync_dirty WHERE kind='message'"))
    }
}
