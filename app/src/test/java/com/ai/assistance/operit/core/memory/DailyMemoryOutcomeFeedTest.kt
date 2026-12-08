package com.ai.assistance.operit.core.memory

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DailyMemoryOutcomeFeedTest {
    private fun action(tool: String = "send_message") = JSONObject().put("id", "act:1").put("owner", "a").put("parent", "private")
        .put("version", 2).put("source_chat", "chat").put("finished_at", 100).put("status", "completed").put("receipt_hash", "hash")
        .put("request", JSONObject().put("tool", tool).put("parameters", "SECRET_INPUT"))
        .put("receipt", JSONObject().put("success", true).put("text", "SECRET_OUTPUT").put("data", "SECRET_DATA"))
    @Test fun objectiveReceiptAndOutboxShareRollbackAndNoExecutorPayloadIsCopied() {
        SQLiteDatabase.create(null).use { db ->
            DailyMemoryOutcomeFeed.install(db)
            DailyMemoryOutcomeFeed.enabled(db, "internal-state:a", true)
            db.beginTransaction()
            DailyMemoryOutcomeFeed.record(db, "internal-state:a", action())
            db.endTransaction() // simulated death before the receipt's transaction committed
            assertTrue(DailyMemoryOutcomeFeed.page(db, "internal-state:a").isEmpty())
            DailyMemoryOutcomeFeed.record(db, "internal-state:a", action())
            DailyMemoryOutcomeFeed.record(db, "internal-state:a", action())
            val rows = DailyMemoryOutcomeFeed.page(db, "internal-state:a")
            assertEquals(1, rows.size)
            assertFalse(rows.single().toString().contains("SECRET_"))
            assertEquals("completed", JSONObject(rows.single().getString("text")).getString("status"))
            assertEquals("act:1", JSONObject(rows.single().getString("text")).getJSONObject("receipt_locator").getString("id"))
            assertTrue(DailyMemoryOutcomeFeed.page(db, "internal-state:b").isEmpty())
            DailyMemoryOutcomeFeed.acknowledge(db, "internal-state:a", rows.single().getString("id"))
            assertTrue(DailyMemoryOutcomeFeed.page(db, "internal-state:a").isEmpty())
        }
    }
    @Test fun memoryReadsAndPublicGroupOperationsDoNotRecursivelyCreatePrivateExperiences() {
        SQLiteDatabase.create(null).use { db ->
            DailyMemoryOutcomeFeed.install(db); DailyMemoryOutcomeFeed.enabled(db, "a", true)
            DailyMemoryOutcomeFeed.record(db, "a", action("companion_memory"))
            DailyMemoryOutcomeFeed.record(db, "a", action().put("parent", "group:g"))
            DailyMemoryOutcomeFeed.record(db, "b", action())
            assertTrue(DailyMemoryOutcomeFeed.page(db, "a").isEmpty())
            assertTrue(DailyMemoryOutcomeFeed.page(db, "b").isEmpty())
        }
    }
}
