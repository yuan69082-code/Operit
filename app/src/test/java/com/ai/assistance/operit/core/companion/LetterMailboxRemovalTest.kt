package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LetterMailboxRemovalTest {
    private var data = JSONObject()
    private fun box(side: SurpriseSide, time: Long = 10L, role: String = "role-A") =
        SurpriseMailbox(data, side, time, role)
    private fun identity(id: String) = JSONObject().put("id", id)
    private fun letter(kind: String = "letter") = JSONObject().put("kind", kind).put("body", "synthetic-body")
    private fun version(box: SurpriseMailbox, id: String) = identity(id)
        .put("expected_version", box.execute("get", identity(id)).getString("expected_version"))

    @Test fun openedDeletionChecksCurrentRecipientCollectionAndRole() {
        box(USER).execute("create", letter(), "a")
        box(ASSISTANT).execute("open", identity("a"))
        val stale = version(box(USER), "a")
        val other = version(box(USER, role = "role-B"), "a")
        assertThrows(IllegalStateException::class.java) { box(USER).execute("delete", other) }
        box(ASSISTANT).execute("collect", version(box(ASSISTANT), "a"))
        assertThrows(IllegalStateException::class.java) { box(USER).execute("delete", stale) }
        assertThrows(IllegalStateException::class.java) { box(USER).execute("delete", version(box(USER), "a")) }
        assertThrows(IllegalStateException::class.java) { box(USER).execute("cancel", identity("a")) }
        data = JSONObject(data.toString())
        val saved = box(ASSISTANT).execute("list", JSONObject().put("folder", "collected"))
        assertEquals(1, saved.getJSONArray("items").length())
        box(ASSISTANT).execute("uncollect", version(box(ASSISTANT), "a"))
        assertThrows(IllegalStateException::class.java) { box(USER).execute("delete", stale) }
        box(USER).execute("delete", version(box(USER), "a"))
        assertEquals(0, data.getJSONArray("items").length())
        assertFalse(data.has("withdrawn"))
        assertFalse(data.toString().contains("synthetic-body"))
        for (who in SurpriseSide.values()) {
            assertThrows(IllegalStateException::class.java) { box(who).execute("get", identity("a")) }
        }
    }

    @Test fun scheduledDiscardDoesNotReadOrRearmAndSecretMailStaysHidden() {
        box(USER).execute("create", letter().put("at", 20L), "locked")
        val inbox = box(ASSISTANT)
        val notice = inbox.notices()
        assertEquals("sealed", notice.single().stage)
        assertTrue(inbox.hasFutureDelivery())
        assertFalse(inbox.execute("get", identity("locked")).has("body"))
        val result = inbox.execute("discard", version(inbox, "locked"))
        assertFalse(result.has("body"))
        inbox.acknowledge(notice)
        assertFalse(inbox.hasFutureDelivery())
        assertTrue(box(ASSISTANT, 21).notices().isEmpty())
        assertFalse(data.toString().contains("opened_ASSISTANT"))
        assertFalse(data.toString().contains("notify_receipts"))
        assertTrue(box(USER).execute("get", identity("locked")).has("body"))
        box(USER).execute("create", letter().put("at", 20L).put("secret", true), "secret")
        assertTrue(inbox.hasFutureDelivery())
        assertTrue(inbox.notices().isEmpty())
        assertThrows(IllegalStateException::class.java) { inbox.execute("discard", identity("secret")) }
        box(USER).execute("delete", version(box(USER), "secret"))
        assertFalse(inbox.hasFutureDelivery())
        assertTrue(box(ASSISTANT, 25).notices().isEmpty())
    }

    @Test fun senderDeletionDoesNotStrandReplyOrRevealDeletedParent() {
        box(ASSISTANT).execute("create", letter(), "parent")
        val user = box(USER)
        user.execute("open", identity("parent"))
        user.execute("create", letter("draft").put("reply_to", "parent"), "draft")
        user.execute("create", letter().put("reply_to", "parent"), "reply")
        box(ASSISTANT).execute("delete", version(box(ASSISTANT), "parent"))
        assertTrue(user.execute("get", identity("reply")).getBoolean("reply_unavailable"))
        assertFalse(user.execute("get", identity("reply")).has("reply_to"))
        assertThrows(IllegalStateException::class.java) {
            user.execute("create", letter().put("reply_to", "parent"), "new")
        }
        user.execute("edit", identity("draft").put("body", "继续写"))
        assertFalse(user.execute("send", identity("draft").put("kind","letter")).has("reply_to"))
    }

    @Test fun newLettersRequireCalendarYearsButKeepDraftsAndQuotations() {
        val fields = letter().put("body","11月2号相见。")
        assertThrows(IllegalArgumentException::class.java) { box(USER).execute("create", fields, "blank") }
        assertFalse(data.has("items"))
        box(USER).execute("create", fields.put("kind", "draft"), "draft")
        assertThrows(IllegalArgumentException::class.java) {
            box(USER).execute("send", identity("draft").put("kind","letter"))
        }
        val body = "2026年11月2号相见。“6月23号”。三月份自由。"
        val sent = box(USER).execute("send", identity("draft").put("kind","letter").put("body",body))
        assertEquals(body, sent.getString("body"))
    }
}
