package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SurpriseMailboxTest {
    private val data = JSONObject()
    private val media = "a4f52c20-a8bd-4ac3-80ad-adca37cc17c2"

    private fun box(side: SurpriseSide, now: Long = 10L) = SurpriseMailbox(data, side, now)
    private fun item(id: String) = JSONObject().put("id", id)
    private fun letter(kind: String = "letter") = JSONObject()
        .put("kind", kind).put("body", "sealed message").put("title", "sealed title")
        .put("stationery", "rose").put("signature", "sealed signature").put("media", media)

    private fun assertSealed(value: Any) {
        val text = value.toString()
        for (field in listOf("sealed", "rose", media, "creator", "opened_USER", "opened_ASSISTANT")) {
            assertFalse(field, text.contains(field))
        }
    }

    @Test fun hiddenDeliveryCannotBeDiscoveredByGuessingAnIdAndDueStillRequiresOpen() {
        box(USER).execute("create", letter().put("at", 20L).put("secret", true), "hidden")
        assertTrue(box(USER).execute("get", item("hidden")).getBoolean("secret"))
        val observer = box(ASSISTANT, 19)
        assertEquals("", observer.hint())
        assertEquals(0, observer.execute("list", JSONObject()).getJSONArray("items").length())
        for (action in listOf("get", "open", "contribute", "cancel", "edit", "send")) {
            val hidden = assertThrows(IllegalStateException::class.java) { observer.execute(action, item("hidden")) }
            val missing = assertThrows(IllegalStateException::class.java) { observer.execute(action, item("missing")) }
            assertEquals(missing.message, hidden.message)
        }
        val due = box(ASSISTANT, 20)
        assertTrue(due.hint().contains("hidden"))
        assertSealed(due.hint())
        val envelope = due.execute("get", item("hidden"))
        assertEquals("ready", envelope.getString("state"))
        assertSealed(envelope)
        assertSealed(due.execute("list", JSONObject()))
        val opened = due.execute("open", item("hidden"))
        assertEquals("sealed message", opened.getString("body"))
        assertEquals(media, opened.getString("media"))
        assertEquals("rose", opened.getString("stationery"))
        assertEquals("sealed signature", opened.getString("signature"))
        assertEquals("", due.hint())
        assertEquals("opened", box(USER, 21).execute("get", item("hidden")).getString("state"))
        assertThrows(IllegalStateException::class.java) { box(USER, 21).execute("cancel", item("hidden")) }
    }

    @Test fun visibleTimedMailStaysSealedAndAReplyRequiresOpeningTheParent() {
        box(ASSISTANT).execute("create", letter().put("at", 12L), "parent")
        val user = box(USER)
        val row = user.execute("list", JSONObject()).getJSONArray("items").getJSONObject(0)
        assertEquals("locked", row.getString("state"))
        assertFalse(row.getBoolean("can_open"))
        assertFalse(row.getBoolean("can_cancel"))
        assertSealed(row)
        assertSealed(user.hint())
        assertTrue(user.hint().contains("parent"))
        assertThrows(IllegalStateException::class.java) { user.execute("open", item("parent")) }
        val reply = letter().put("reply_to", "parent")
        assertThrows(IllegalArgumentException::class.java) { box(USER, 12).execute("create", reply, "child") }
        box(USER, 12).execute("open", item("parent"))
        box(USER, 13).execute("create", reply, "child")
        val other = box(ASSISTANT, 13)
        assertFalse(other.execute("get", item("child")).has("reply_to"))
        assertEquals("parent", other.execute("open", item("child")).getString("reply_to"))
        val summary = other.execute("list", JSONObject()).getJSONArray("items").getJSONObject(0)
        assertEquals("sealed title", summary.getString("title"))
        for (key in listOf("body", "signature", "media", "parts")) assertFalse(summary.has(key))
    }

    @Test fun blindAnswersAreImmutableAndRevealedSeparatelyToEachViewer() {
        box(ASSISTANT).execute("create", letter("question").put("title", "public prompt").put("at", 30L), "q")
        val user = box(USER)
        assertFalse(user.hint().contains("public prompt"))
        val before = user.execute("get", item("q"))
        assertEquals("public prompt", before.getString("title"))
        assertTrue(before.getBoolean("can_contribute"))
        assertSealed(before)
        assertThrows(IllegalStateException::class.java) { box(USER, 30).execute("open", item("q")) }
        val answer = item("q").put("body", "my answer")
        assertThrows(IllegalStateException::class.java) { box(ASSISTANT).execute("contribute", answer) }
        val submitted = user.execute("contribute", answer)
        assertSealed(submitted)
        assertEquals("locked", submitted.getString("state"))
        assertFalse(submitted.getBoolean("can_contribute"))
        assertThrows(IllegalStateException::class.java) { user.execute("contribute", answer) }
        assertThrows(IllegalStateException::class.java) { box(ASSISTANT).execute("cancel", item("q")) }
        assertThrows(IllegalStateException::class.java) { box(ASSISTANT).execute("edit", answer) }
        assertThrows(IllegalStateException::class.java) { user.execute("open", item("q")) }
        val creator = box(ASSISTANT, 30)
        assertTrue(creator.hint().contains("q"))
        assertFalse(creator.execute("get", item("q")).toString().contains("my answer"))
        val published = creator.execute("open", item("q")).getJSONArray("parts").getJSONObject(0)
        assertEquals("my answer", published.getString("body"))
        assertFalse(published.getBoolean("mine"))
        assertSealed(box(USER, 31).execute("get", item("q")))
        published.put("body", "tampered")
        val both = box(USER, 31).execute("open", item("q"))
        assertEquals("sealed message", both.getString("body"))
        assertEquals("my answer", both.getJSONArray("parts").getJSONObject(0).getString("body"))
        assertTrue(both.getJSONArray("parts").getJSONObject(0).getBoolean("mine"))
    }

    @Test fun sharedCapsulesFilterContributionsUntilEachOpensAndNeedNoSecondParticipant() {
        val owner = box(USER)
        val other = box(ASSISTANT)
        owner.execute("create", letter("capsule").put("at", 20L), "both")
        owner.execute("create", letter("capsule").put("at", 20L), "single")
        owner.execute("contribute", item("both").put("body", "sealed addition"))
        repeat(2) {
            val result = other.execute("contribute", item("both").put("body", "second-$it"))
            assertEquals(it + 1, result.getJSONArray("parts").length())
            assertSealed(result)
        }
        assertFalse(owner.execute("get", item("both")).toString().contains("second-"))
        assertThrows(IllegalStateException::class.java) { owner.execute("cancel", item("both")) }
        assertThrows(IllegalStateException::class.java) { other.execute("open", item("both")) }
        val recipient = box(ASSISTANT, 20)
        assertThrows(IllegalStateException::class.java) {
            recipient.execute("contribute", item("both").put("body", "late"))
        }
        assertEquals("sealed message", recipient.execute("open", item("single")).getString("body"))
        assertEquals(3, recipient.execute("open", item("both")).getJSONArray("parts").length())
        assertFalse(box(USER, 20).execute("get", item("both")).toString().contains("second-"))
        assertTrue(box(USER, 20).execute("open", item("both")).toString().contains("second-1"))
    }

    @Test fun selfDeliveryKeepsBothContentAndContributionsSealedAndExcludesTheOtherSide() {
        for (kind in listOf("capsule", "letter")) {
            val self = box(USER)
            val result = self.execute("create", letter(kind).put("self", true).put("at", 25L), kind)
            assertSealed(result)
            if (kind == "capsule") assertSealed(self.execute("contribute", item(kind).put("body", "sealed extra")))
            assertSealed(self.execute("get", item(kind)))
            assertThrows(IllegalStateException::class.java) { self.execute("open", item(kind)) }
            assertSealed(box(USER, 25).execute("get", item(kind)))
            assertEquals(media, box(USER, 25).execute("open", item(kind)).getString("media"))
            assertThrows(IllegalStateException::class.java) { box(ASSISTANT, 25).execute("get", item(kind)) }
        }
        assertEquals("", box(ASSISTANT, 30).hint())
        assertEquals(0, box(ASSISTANT, 30).execute("list", JSONObject()).getJSONArray("items").length())
    }

    @Test fun eggsRequireTheRightRecipientAndExactEventAndOnlyFireOnce() {
        val user = box(USER)
        val recipient = box(ASSISTANT)
        for (event in listOf("wake", "chapter", "milestone")) {
            val key = if (event == "wake") "" else "target"
            user.execute("create", letter("egg").put("trigger", event).put("key", key), event)
            assertFalse(user.signal(event, key))
            assertEquals("", recipient.hint())
            assertThrows(IllegalStateException::class.java) { recipient.execute("get", item(event)) }
            if (key.isNotEmpty()) {
                assertFalse(recipient.signal(event, "target 2"))
                assertFalse(recipient.signal(if (event == "chapter") "milestone" else "chapter", key))
            }
            assertTrue(recipient.signal(event, key))
            assertFalse(recipient.signal(event, key))
            assertSealed(recipient.execute("get", item(event)))
            assertEquals(media, recipient.execute("open", item(event)).getString("media"))
        }
        recipient.execute("create", letter("egg").put("trigger", "wake"), "reverse")
        assertFalse(recipient.signal("wake", ""))
        assertTrue(user.signal("wake", ""))
    }

    @Test fun draftsStayPrivateAndSendingIsAtomicAndMovesTheItemToTheOutbox() {
        val user = box(USER)
        user.execute("create", letter("draft"), "d")
        val other = box(ASSISTANT)
        assertThrows(IllegalStateException::class.java) { other.execute("get", item("d")) }
        assertEquals("", other.hint())
        user.execute("edit", item("d").put("body", "revised").put("media", ""))
        assertThrows(IllegalArgumentException::class.java) { user.execute("send", item("d").put("kind", "capsule")) }
        assertEquals("revised", user.execute("get", item("d")).getString("body"))
        assertEquals("d", user.execute("send", item("d").put("kind", "letter")).getString("id"))
        assertThrows(IllegalStateException::class.java) { user.execute("edit", item("d")) }
        val opened = other.execute("open", item("d"))
        assertFalse(opened.has("media"))
        assertEquals("revised", opened.getString("body"))
        user.execute("create", letter("draft"), "drop")
        user.execute("cancel", item("drop"))
        assertThrows(IllegalStateException::class.java) { user.execute("get", item("drop")) }
    }

    @Test fun folderPagingFiltersHiddenRowsBeforeCounting() {
        val user = box(USER)
        user.execute("create", letter(), "a")
        user.execute("create", letter("draft"), "private")
        user.execute("create", letter(), "b")
        user.execute("create", letter().put("secret", true).put("at", 20L), "later")
        fun page(side: SurpriseSide, folder: String, offset: Int = 0) = box(side).execute(
            "list", JSONObject().put("folder", folder).put("offset", offset).put("limit", 1)
        )
        val first = page(ASSISTANT, "inbox")
        assertEquals(1, first.getInt("next_offset"))
        assertEquals("b", first.getJSONArray("items").getJSONObject(0).getString("id"))
        val second = page(ASSISTANT, "inbox", 1)
        assertFalse(second.has("next_offset"))
        assertEquals("a", second.getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals("private", page(USER, "draft").getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals("later", page(USER, "sent").getJSONArray("items").getJSONObject(0).getString("id"))
        assertEquals(0, page(USER, "inbox").getJSONArray("items").length())
    }

    @Test fun pendingShowsOnlyActionableItemsAndIncludesSharedResultsForTheirCreator() {
        val user = box(USER)
        val recipient = box(ASSISTANT)
        val query = JSONObject().put("folder", "pending")
        user.execute("create", letter("question"), "q")
        user.execute("create", letter().put("at", 20L), "timed")
        user.execute("create", letter("egg").put("trigger", "wake"), "egg")
        assertEquals("locked", user.execute("get", item("egg")).getString("state"))
        assertEquals(0, user.execute("list", query).getJSONArray("items").length())
        assertEquals("q", recipient.execute("list", query).getJSONArray("items").getJSONObject(0).getString("id"))
        recipient.execute("contribute", item("q").put("body", "response"))
        assertEquals("q", user.execute("list", query).getJSONArray("items").getJSONObject(0).getString("id"))
        user.execute("open", item("q"))
        assertEquals(0, user.execute("list", query).getJSONArray("items").length())
        recipient.signal("wake", "")
        assertEquals("sent", user.execute("get", item("egg")).getString("state"))
        assertEquals(2, recipient.execute("list", query).getJSONArray("items").length())
        assertEquals(3, box(ASSISTANT, 20).execute("list", query).getJSONArray("items").length())
    }

    @Test fun invalidPayloadsCannotSetAuthorityClockStateOrAttachmentPaths() {
        val user = box(USER)
        for (request in listOf(
            letter().put("creator", "ASSISTANT"), letter().put("role", "foreign"),
            letter().put("now", 1), letter().put("opened_USER", true), letter().put("id", "spoof"),
            letter().put("media", "../private"), letter().put("at", "2000"), letter().put("at", 10),
            letter().put("secret", true), letter().put("self", true), letter().put("body", "x".repeat(12001)),
            letter("question").put("title", ""), letter("question").put("body", " "),
            letter("egg").put("trigger", "chapter"), letter("draft").put("at", 30),
            letter("capsule"), letter().put("stationery", "unknown"), letter().put("body", JSONObject())
        )) assertThrows(IllegalArgumentException::class.java) { user.execute("create", request, "bad") }
        assertEquals(0, user.execute("list", JSONObject()).getJSONArray("items").length())
    }
}
