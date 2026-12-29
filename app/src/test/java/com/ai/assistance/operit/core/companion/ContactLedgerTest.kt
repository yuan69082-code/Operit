package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ContactLedgerTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun stage(role: String, chat: String, at: Long, publicText: String? = null) {
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        db.beginTransaction()
        try {
            ContactLedger.recordInsert(db, role, chat, at, publicText)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Test fun committedReceiptIsVisibleBeforeProjectionAndCannotCountTwice() {
        val role = "actor"
        val chat = "turn"
        stage(role, chat, 1100, "hello")
        stage(role, chat, 1050)
        fun count() = ContactLedger.read(context, role, chat).getInt("unanswered")
        assertEquals(1, count())
        assertEquals(1, count())
        val db = AppDatabase.getDatabase(context).openHelper.writableDatabase
        db.execSQL("CREATE TEMP TRIGGER keep_ack BEFORE DELETE ON contact_receipts BEGIN SELECT RAISE(IGNORE); END")
        try {
            ContactLedger.committed(context, role, chat)
            assertEquals(1, count())
            stage(role, chat, 1200, "one more")
            assertEquals(2, count())
        } finally {
            db.execSQL("DROP TRIGGER keep_ack")
        }
        stage(role, chat, 1300)
        assertEquals(0, count())
        ContactLedger.update(context, role, chat) { it.put("open", "mine") }
        assertEquals("mine", ContactLedger.read(context, role, chat).getString("open"))
        assertEquals(0, count())
        assertEquals(0, ContactLedger.read(context, "other", chat).length())
    }

    @Test fun onlyAnInputToThisRecipientResetsTheirOwnCounters() {
        for (role in listOf("A", "B")) ContactLedger.update(context, role, "X") {
            it.put("unanswered", 2).put("quiet_streak", 9).put("open", "mine-$role")
                .put("last_contact_at", 100L).put("last_user_at", 90L)
        }
        stage("B", "X", 200L)
        assertEquals(0, ContactLedger.read(context, "B", "X").getInt("unanswered"))
        assertEquals(0, ContactLedger.read(context, "B", "X").getInt("quiet_streak"))
        assertEquals("mine-B", ContactLedger.read(context, "B", "X").getString("open"))
        stage("A", "Y", 210L)
        assertEquals(0, ContactLedger.read(context, "A", "Y").length())
        stage("A", "X", 99L)
        assertEquals(2, ContactLedger.read(context, "A", "X").getInt("unanswered"))
        assertEquals(9, ContactLedger.read(context, "A", "X").getInt("quiet_streak"))
        stage("A", "X", 220L)
        assertEquals(0, ContactLedger.read(context, "A", "X").getInt("unanswered"))
        ContactLedger.update(context, "A", "X") { it.put("unanswered", 1) }
        stage("A", "X", 220L)
        assertEquals(1, ContactLedger.read(context, "A", "X").getInt("unanswered"))
    }

    @Test fun staleSelectionCannotTransferUnansweredCountsOrOpenNotes() {
        fun write(role: String, chat: String, text: String) = ContactLedger.update(context, role, chat) {
            it.put("open", text).put("last_contact_text", "sent-$text").put("unanswered", 2)
        }
        val a = write("A", "solo", "first")
        assertEquals(0, ContactLedger.read(context, "B", "solo").length())
        assertEquals(0, ContactLedger.read(context, null, "solo").length())
        assertEquals(0, ContactLedger.read(context, "A", "other").length())
        write("B", "solo", "second")
        assertEquals(a.toString(), ContactLedger.read(context, "A", "solo").toString())
        write("A:B", "C", "third")
        assertEquals(0, ContactLedger.read(context, "A", "B:C").length())
    }

    @Test fun oldUnattributedRecordSurvivesWithoutBeingAdoptedByAnAssistant(): Unit = runBlocking {
        val old = CompanionStore(context).update("ledger:old-window") { it.put("open", "legacy") }
        for (role in listOf("A", "B")) {
            assertEquals(0, ContactLedger.read(context, role, "old-window").length())
            ContactLedger.update(context, role, "old-window") { it.put("open", "owned-$role") }
        }
        withContext(AssistantScope.executionContext("B")) {
            assertEquals("owned-B", ContactLedger.read(context, "B", "old-window").getString("open"))
            assertThrows(IllegalArgumentException::class.java) { ContactLedger.read(context, "A", "old-window") }
            assertThrows(IllegalArgumentException::class.java) { ContactLedger.update(context, "A", "old-window") { it.put("x", 1) } }
            assertThrows(IllegalStateException::class.java) { ContactLedger.legacyForUser(context, "old-window") }
        }
        assertEquals(old.toString(), ContactLedger.legacyForUser(context, "old-window").toString())
    }
}
