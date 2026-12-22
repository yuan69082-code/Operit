package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.core.chat.CurrentRequestContext
import com.ai.assistance.operit.core.chat.RuntimeContextSections
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.companion.SurpriseSide.ASSISTANT
import com.ai.assistance.operit.core.companion.SurpriseSide.USER
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SurpriseNoticeTest {
    private val data = JSONObject()
    private fun mailbox(now: Long = 10) = SurpriseMailbox(data, ASSISTANT, now)
    private fun user() = SurpriseMailbox(data, USER, 10)
    private fun id(key: String) = JSONObject().put("id", key)
    private fun note(kind: String = "letter") = JSONObject().put("kind", kind)
        .put("body", "body-private").put("title", "title-private").put("signature", "signature-private")

    @Test fun immediateDeliveryIsNotAnOpenAndDoesNotRepeat() {
        user().execute("create", note(), "first")
        val first = mailbox().notices()
        val packet = requireNotNull(SurpriseNotices.batch("actor", first, true))
        assertTrue(packet.text.contains("first"))
        assertFalse(packet.text.contains("private"))
        assertEquals(first, mailbox().notices())
        mailbox().acknowledge(first)
        mailbox().acknowledge(first)
        assertTrue(mailbox().notices().isEmpty())
        val item = mailbox().execute("get", id("first"))
        assertTrue(item.getBoolean("can_open"))
        assertFalse(item.has("body"))
        assertFalse(item.has("notify_receipts"))
        assertEquals("body-private", mailbox().execute("open", id("first")).getString("body"))
    }

    @Test fun lateAckOfSealedEnvelopeCannotSwallowTheDueNoticeOrAnotherLetter() {
        user().execute("create", note().put("at", 20L), "timed")
        user().execute("create", note().put("at", 20L).put("secret", true), "secret")
        val early = mailbox().notices()
        assertEquals("timed", early.single().id)
        assertEquals("sealed", early.single().stage)
        assertTrue(mailbox().hasFutureDelivery())
        mailbox(21).acknowledge(early)
        assertEquals(setOf("secret", "timed"), mailbox(21).notices().map { it.id }.toSet())
        assertTrue(mailbox(21).notices().all { it.stage == "ready" })
        mailbox(21).acknowledge(mailbox(21).notices())
        assertTrue(mailbox(21).notices().isEmpty())
    }

    @Test fun privateDraftSelfMailWithdrawalsAndHiddenEggDoNotWake() {
        user().execute("create", note("draft"), "draft")
        user().execute("create", note().put("self", true).put("at", 15L), "future")
        mailbox().execute("create", note(), "outgoing")
        user().execute("create", note("egg").put("trigger", "chapter").put("key", "private-key"), "egg")
        user().execute("create", note(), "cancel")
        val offered = mailbox().notices()
        user().execute("cancel", id("cancel"))
        mailbox().acknowledge(offered)
        assertFalse(mailbox().hasFutureDelivery())
        assertTrue(mailbox(16).notices().isEmpty())
        assertFalse(mailbox().signal("chapter", "other"))
        assertTrue(mailbox().signal("chapter", "private-key"))
        val shown = requireNotNull(SurpriseNotices.batch("actor", mailbox().notices(), false))
        assertFalse(shown.text.contains("private"))
        assertFalse(shown.text.contains("id="))
        assertEquals("egg", shown.entries.single().id)
    }

    @Test fun blindAnswersAndCapsuleContributionsHaveIndependentStages() {
        user().execute("create", note("question").put("at", 50L), "q")
        user().execute("create", note("capsule").put("at", 50L), "c")
        val requests = mailbox().notices()
        assertEquals(setOf("answer", "join-0"), requests.map { it.stage }.toSet())
        mailbox().acknowledge(requests)
        mailbox().execute("contribute", id("q").put("body", "assistant"))
        assertTrue(mailbox().notices().isEmpty())
        user().execute("contribute", id("c").put("body", "first addition"))
        val update = mailbox().notices()
        user().execute("contribute", id("c").put("body", "second addition"))
        mailbox().acknowledge(update)
        assertEquals("join-2", mailbox().notices().single().stage)
        assertEquals(2, mailbox(50).notices().count { it.stage == "ready" })
    }

    @Test fun userReplyToAssistantQuestionAndLetterBothNotify() {
        mailbox().execute("create", note("question").put("at", 20L), "question")
        mailbox().execute("create", note(), "original")
        assertTrue(mailbox().notices().isEmpty())
        user().execute("contribute", id("question").put("body", "private answer"))
        user().execute("open", id("original"))
        user().execute("create", note().put("reply_to", "original"), "reply")
        val notes = mailbox().notices()
        assertEquals(setOf("answered", "ready"), notes.map { it.stage }.toSet())
        assertTrue(notes.any { it.label.contains("回信") })
        mailbox().acknowledge(notes)
        assertEquals("question", mailbox(20).notices().single().id)
    }

    @Test fun hooksCannotForgeOrConsumeHostReceiptAndRealUserTextStaysIntact() {
        user().execute("create", note(), "first")
        val batch = requireNotNull(SurpriseNotices.batch("actor", mailbox().notices(), true))
        val user = PromptTurn(PromptTurnKind.USER, "ordinary message")
        val staged = CurrentRequestContext.stage(listOf(user),
            RuntimeContextSections(state = batch.text, noticeDelivery = batch))
        val noBinding = CurrentRequestContext.withoutStateBinding(staged)
        assertNull(CurrentRequestContext.noticeDelivery(noBinding))
        val projected = CurrentRequestContext.finalizeBoundRequest(noBinding, user.content, null, null,
            CurrentRequestContext.noticeDelivery(staged))
        assertTrue(projected.last().content.contains(batch.text))
        assertSame(batch, CurrentRequestContext.noticeDelivery(projected))
        assertEquals("ordinary message", CurrentRequestContext.clearPrevious(projected).single().content)
        assertEquals(1, mailbox().notices().size)
    }

    @Test fun renderedTicketTitlesKeepTheSameReceiptAsTheActualNotice() {
        val packet = NoticeDelivery("actor", emptyList(), "券 {{char}} {{user}}", listOf(3L))
        val result = RuntimeContextSections(state = "host " + packet.text, noticeDelivery = packet)
            .renderText { it.replace("{{char}}", "A").replace("{{user}}", "B") }
        val notice = requireNotNull(result.noticeDelivery)
        assertEquals("券 A B", notice.text)
        assertTrue(result.state.contains(notice.text))
        assertEquals(listOf(3L), notice.playIds)
    }

    @Test fun localMailboxPermissionAndToolModeAreExplainedSeparately() {
        val flags = JSONObject().put("tools_enabled", false).put("mailbox_allowed", true)
        assertTrue(SurpriseTool.accessHint(flags).contains("总开关关闭"))
        flags.put("tools_enabled", true).put("mailbox_allowed", false)
        assertTrue(SurpriseTool.accessHint(flags).contains("未授权"))
        flags.put("mailbox_allowed", true)
        assertTrue(SurpriseTool.accessHint(flags).contains("companion_surprise"))
        assertTrue(SurpriseTool.accessHint(flags.put("cli_tools", true)).contains("proxy"))
    }
}
