package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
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

    @Test fun onlyAnInputToThisRecipientResetsTheirOwnCounters() {
        for (role in listOf("A", "B")) ContactLedger.update(context, role, "X") {
            it.put("unanswered", 2).put("quiet_streak", 9).put("open", "mine-$role")
                .put("last_contact_at", 100L).put("last_user_at", 90L)
        }
        ContactLedger.userMessageSaved(context, "B", "X", 200L)
        assertEquals(0, ContactLedger.read(context, "B", "X").getInt("unanswered"))
        assertEquals(0, ContactLedger.read(context, "B", "X").getInt("quiet_streak"))
        assertEquals("mine-B", ContactLedger.read(context, "B", "X").getString("open"))
        ContactLedger.userMessageSaved(context, "A", "Y", 210L)
        assertEquals(0, ContactLedger.read(context, "A", "Y").length())
        ContactLedger.userMessageSaved(context, "A", "X", 99L)
        assertEquals(2, ContactLedger.read(context, "A", "X").getInt("unanswered"))
        assertEquals(9, ContactLedger.read(context, "A", "X").getInt("quiet_streak"))
        ContactLedger.userMessageSaved(context, "A", "X", 220L)
        assertEquals(0, ContactLedger.read(context, "A", "X").getInt("unanswered"))
        ContactLedger.update(context, "A", "X") { it.put("unanswered", 1) }
        ContactLedger.userMessageSaved(context, "A", "X", 220L)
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
