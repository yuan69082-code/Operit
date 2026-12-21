package com.ai.assistance.operit.core.companion

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ExperienceContinuityTest {
    private val data = InternalStateDocument(JSONObject(), object : InternalStateHistoryAccess {
        override fun definition(id: String, version: Int): JSONObject? = null
        override fun latestContact(chat: String?, at: Long): Long? = null
        override fun contacts(chat: String?, after: Long, until: Long): Sequence<Long> = emptySequence()
        override fun experienceOccurrence(id: String, eventId: String): JSONObject? = null
        override fun experienceClassification(id: String, eventId: String) = JSONObject().put("bearing", "similar")
    })

    private fun report(kind: String, event: String = "one") = JSONObject().put("kind", "experience").put("id", "song")
        .put("development", JSONObject().put("kind", kind).put("event_id", event).put("observation", "一首歌"))
    private fun situation(action: JSONObject, old: JSONObject? = null) = JSONObject(action.toString())
        .put("reality", "SOURCE_BOUND_INTERPRETATION").put("event_fingerprint", "one")
        .also { ExperienceSituation.apply(data, old, action, it) }
    private fun row(content: JSONObject) = JSONObject().put("version", 1).put("id", "song")
        .put("storage_kind", "experience").put("content", content)
    private fun classified() = report("occurrence").put("situation", "一起听歌时用昵称开玩笑")
        .put("cues", JSONArray().put("小月亮")).apply { getJSONObject("development").put("bearing", "similar") }

    @Test fun localCueRetrievesAsCandidateOnlyAndCanBeWithdrawn() {
        val current = row(situation(classified()))
        val before = current.toString()
        fun candidates(r: JSONObject) = SubjectRecall.ranked(sequenceOf(requireNotNull(SubjectRecall.entry(r))), "小月亮", "chat", 4)
        assertEquals(listOf("song"), candidates(current))
        assertEquals(before, current.toString())
        val content = current.getJSONObject("content")
        assertFalse(content.has("cues"))
        assertTrue(ExperienceSituation.brief(content).contains("仅供联想"))
        val retained = situation(report("recall"), current)
        assertEquals(1, retained.getJSONObject("situation_summary").getInt("similar"))
        assertEquals(listOf("song"), candidates(row(retained)))
        val cleared = situation(report("explanation").put("cues", JSONArray()), current)
        assertTrue(candidates(row(cleared)).isEmpty())
        val correction = report("correction").apply { getJSONObject("development").put("bearing", "other") }
        assertTrue(candidates(row(situation(correction, current))).isEmpty())
    }

    @Test fun nameAloneOrSpeculationCannotAttachCues() {
        val unverified = report("recall").put("situation", "平时聊天").put("cues", JSONArray().put("小月亮"))
        assertEquals("CONFIRMED_SITUATION_REQUIRED", assertThrows(InternalStateReportIssue::class.java) {
            situation(unverified)
        }.rule)
        val verified = row(situation(classified()))
        assertEquals("CONFIRMED_SITUATION_REQUIRED", assertThrows(InternalStateReportIssue::class.java) {
            situation(report("uncertain").put("cues", JSONArray().put("新绰号")), verified)
        }.rule)
        assertEquals("ITEM_LIMIT", assertThrows(InternalStateReportIssue::class.java) {
            situation(classified().put("cues", JSONArray((0..6).map { "线索$it" })))
        }.rule)
    }

    private fun update(old: JSONObject?, action: JSONObject, now: Long = 20L, delivered: Set<String> = setOf("user"),
                       bindings: JSONObject = JSONObject().put("user", JSONObject().put("source", "user_message").put("hash", "abc"))): JSONObject {
        val content = JSONObject(action.toString()).put("bindings", bindings)
        ExperienceContinuity.apply(data, old, action, content, bindings, now)
        ExperienceFollowUp.apply(data, old, action, content, delivered)
        return row(content).put("version", (old?.getInt("version") ?: 0) + 1)
    }
    private fun start(kind: String = "share"): JSONObject {
        val bindings = JSONObject().put("saved", JSONObject().put("type", "saved_chat_excerpt").put("author", "me")
            .put("hash", "sent").put("snapshot", JSONObject().put("at", 5).put("text", "我把这首歌分享给你")))
        return update(null, report("occurrence").put("purpose", "我想让你也听到这段前奏")
            .put("follow_up", JSONObject().put("kind", kind).put("state", "waiting")), now = 10, bindings = bindings)
    }
    private fun feedback(quote: String = "前奏很好听") = report("continuation")
        .put("follow_up", JSONObject().put("state", "received"))
        .apply { getJSONObject("development").put("source_anchor", JSONObject().put("evidence", "user").put("quote", quote)) }
    private fun user(at: Long) {
        data.put("events", JSONArray().put(JSONObject().put("source", "user_message").put("id", "user")
            .put("at", 15).put("message_source_at", at).put("detail", "前奏很好听，不过我不喜欢结尾")))
    }

    @Test fun optionalWaitSurvivesTopicChangeAndReleaseCanStillReceiveLateFeedback() {
        val first = start()
        assertTrue(ExperienceFollowUp.brief(first.getJSONObject("content")).contains("我想让你"))
        val other = update(first, report("recall").put("text", "我在想别的事"))
        val waiting = other.getJSONObject("content").getJSONObject("follow_up")
        assertEquals("waiting", waiting.getString("state"))
        assertFalse(waiting.has("feedback_version"))
        val released = update(other, report("continuation").put("follow_up", JSONObject().put("state", "released")))
        assertTrue(ExperienceFollowUp.brief(released.getJSONObject("content")).contains("不再等待"))
        user(15)
        val got = update(released, feedback())
        val after = update(got, report("explanation").put("text", "我后来才明白她喜欢的是前奏"))
        val content = after.getJSONObject("content")
        val note = content.getJSONObject("follow_up")
        assertEquals("received", note.getString("state"))
        assertEquals(4, note.getInt("feedback_version"))
        assertEquals(1, content.getInt("recorded_occurrences"))
        assertFalse(note.toString().contains("前奏"))
        assertTrue(ExperienceFollowUp.brief(content).contains("不代表已解决"))
        assertEquals("waiting", first.getJSONObject("content").getJSONObject("follow_up").getString("state"))
    }

    @Test fun aReceiptGuessUndeliveredMessageOrOldMessageCannotCloseTheLoop() {
        val first = start("promise")
        user(15)
        fun rejected(rule: String, block: () -> Unit) {
            assertEquals(rule, assertThrows(InternalStateReportIssue::class.java) { block() }.rule)
        }
        rejected("USER_FEEDBACK_REQUIRED") { update(first, feedback(), delivered = emptySet()) }
        rejected("QUOTE_NOT_IN_SOURCE") { update(first, feedback("她肯定特别喜欢")) }
        rejected("FEEDBACK_REQUIRED") { update(first, feedback().apply { getJSONObject("development").remove("source_anchor") }) }
        rejected("FOLLOW_UP_CHANGED") { update(first, feedback().apply { getJSONObject("development").put("event_id", "wrong") }) }
        rejected("FOLLOW_UP_ORIGIN") { update(null, feedback().apply { getJSONObject("follow_up").put("kind", "promise") }) }
        user(4)
        rejected("FEEDBACK_BEFORE_ORIGIN") { update(first, feedback()) }
        fun source(type: String, author: String) = JSONObject().put("user", JSONObject().put("type", type)
            .put("author", author).put("snapshot", JSONObject().put("text", "前奏很好听").put("at", 14)))
        for ((type, author) in listOf("actual_operation" to "host_executor", "saved_chat_excerpt" to "me",
            "subject_experience" to "me", "dream_not_reality" to "user")) {
            rejected("USER_FEEDBACK_REQUIRED") {
                update(first, feedback(), bindings = source(type, author), delivered = emptySet())
            }
        }
        val read = update(first, feedback(), bindings = source("saved_chat_excerpt", "user"), delivered = emptySet())
        assertTrue(ExperienceFollowUp.brief(read.getJSONObject("content")).contains("承诺"))
        assertEquals("received", read.getJSONObject("content").getJSONObject("follow_up").getString("state"))
    }

    @Test fun formUsesTheExistingEventAndNeverAssumesAnAnswerOrClearsCues() {
        fun form(options: JSONObject, original: JSONObject? = null) = JSONObject().also {
            SubjectSubmissionForms.experienceFields(it, options, original)
        }
        val options = JSONObject().put("follow_up", "received")
        assertEquals("FOLLOW_UP_ORIGIN", assertThrows(InternalStateReportIssue::class.java) { form(options) }.rule)
        val first = form(JSONObject().put("follow_up", "waiting").put("cues", true))
        assertTrue(first.has("purpose"))
        assertTrue(first.getJSONObject("development").has("bearing"))
        assertTrue(first.getJSONArray("cues").isNull(0))
        val original = start().getJSONObject("content")
        val feedback = form(options, original)
        val development = feedback.getJSONObject("development")
        assertEquals("one", development.getString("event_id"))
        assertTrue(development.getJSONObject("source_anchor").isNull("quote"))
        assertFalse(feedback.has("cues"))
        assertFalse(form(JSONObject().put("follow_up", "released"), original).has("development"))
    }

    @Test fun originalAndReinterpretationStaySeparateAndBadEvidenceCannotOverwriteTheHead() {
        fun frame(at: Long, vararg sources: JSONObject) = InternalStateFrame("turn-$at", "owner", "chat", 0,
            at, setOf("user"), emptyMap(), 1, materialSources = sources.associate { it.getString("id") to it.toString() })
        fun save(f: InternalStateFrame, action: JSONObject, version: Int, ref: String, text: String): JSONObject {
            action.put("expected_version", version).put("evidence", JSONArray().put(ref)).put("text", text)
                .put("status", "active").put("scope", "这首歌").put("uncertainty", "她怎么想由她自己说")
            LifeUnderstandings.apply(data, f, JSONArray().put(action), f.at)
            return requireNotNull(CategoryEvents.row(data, "experience", "song"))
        }
        val saved = JSONObject().put("id", "saved").put("type", "saved_chat_excerpt").put("author", "owner")
            .put("at", 5).put("status", "retrieved").put("owner", "owner").put("text", "我把这首歌分享给你")
            .put("locator", JSONObject().put("chat_id", "chat").put("message_id", "11"))
        val first = report("occurrence").put("purpose", "我希望一起听歌")
            .put("subject", JSONObject().put("kind", "matter").put("label", "共同听歌").put("identity", "这次分享"))
            .put("follow_up", JSONObject().put("kind", "share").put("state", "waiting"))
        first.getJSONObject("development").put("source_anchor",
            JSONObject().put("evidence", "saved").put("quote", "我把这首歌分享给你"))
        val original = save(frame(10, saved), first, 0, "saved", "我当时很期待")
        val read = LifeUnderstandings.material(original)
        assertTrue(read.getString("text").contains("在等回应"))
        user(15)
        data.getJSONArray("events").getJSONObject(0).put("sequence", 1)
        val later = frame(20, read)
        assertEquals("QUOTE_NOT_IN_SOURCE", assertThrows(InternalStateReportIssue::class.java) {
            save(later, feedback("她全部都喜欢"), 1, "user", "我猜她喜欢")
        }.rule)
        assertEquals(1, requireNotNull(CategoryEvents.row(data, "experience", "song")).getInt("version"))
        val updated = save(later, feedback(), 1, "user", "我现在知道她只喜欢一部分")
        val content = updated.getJSONObject("content")
        assertEquals(1, content.getInt("recorded_occurrences"))
        val text = LifeUnderstandings.material(updated).getString("text")
        assertTrue(text, text.contains("当时理解 我当时很期待"))
        assertTrue(text, text.contains("当前理解 我现在知道她只喜欢一部分"))
        assertTrue(text, text.contains("已收到回应 v2"))
        assertTrue(text, text.contains("我希望一起听歌"))
        assertFalse(text.contains("我把这首歌分享给你"))
        assertFalse(requireNotNull(SubjectRecall.entry(updated)).terms.contains("前奏"))
        assertEquals("我把这首歌分享给你", original.getJSONObject("content").getJSONObject("development")
            .getJSONObject("source_anchor").getString("quote"))
        assertEquals("前奏很好听", content.getJSONObject("development").getJSONObject("source_anchor").getString("quote"))
    }

    @Test fun failedSendIsAnExperienceButCannotBeTheOriginOfAShare() {
        fun send(outcome: String): JSONObject {
            val source = JSONObject().put("type", "actual_operation").put("hash", "operation")
                .put("snapshot", JSONObject().put("at", 7).put("text", JSONObject().put("execution", outcome).toString()))
            return update(null, report("occurrence").put("follow_up",
                JSONObject().put("kind", "share").put("state", "waiting")), bindings = JSONObject().put("sent", source))
        }
        assertEquals("waiting", send("completed").getJSONObject("content").getJSONObject("follow_up").getString("state"))
        for (outcome in listOf("failed", "unknown_or_in_progress", "partial", "denied")) {
            assertEquals("FOLLOW_UP_ORIGIN", assertThrows(InternalStateReportIssue::class.java) { send(outcome) }.rule)
        }
    }

    @Test fun retroactiveNotesUseTheOriginalMessageOrderInsteadOfJournalWriteTimes() {
        val first = start()
        user(8) // shared at 5, replied at 8, entered in the journal at 10
        val read = update(first, feedback())
        assertEquals("received", read.getJSONObject("content").getJSONObject("follow_up").getString("state"))
        user(5) // the original message cannot also be a reply
        assertEquals("FEEDBACK_BEFORE_ORIGIN", assertThrows(InternalStateReportIssue::class.java) {
            update(first, feedback())
        }.rule)
    }

    @Test fun shortConcernRetainsTheSameContextualCueWithoutAddingAnAttentionTag() {
        val frame = InternalStateFrame("turn", "owner", "chat", 0, 10, emptySet(), emptyMap(), 0)
        val attention = JSONObject().put("horizon", "short_term").put("pinned", false).put("protected", false)
            .put("brief", "想一起听歌").put("focus", "一起听歌").put("importance", "日常乐趣")
        val record = row(situation(classified()).put("attention", attention).put("status", "active")
            .put("recorded_occurrences", 1)).put("at", 10).put("owner", "owner")
        SubjectConcerns.index(data, frame, record)
        val index = requireNotNull(CategoryEvents.row(data, SubjectConcerns.INDEX, "experience:song"))
        fun reason() = RecentRecall.select(sequenceOf(index), "小月亮", 30, 0, 1).single().getString("surface_reason")
        assertEquals("CURRENT_INPUT_RELEVANCE", reason())
        assertFalse(index.has("tags"))
        assertTrue(LifeUnderstandings.material(record).getString("text").contains("仅供联想"))
        index.remove("cues")
        assertEquals("ACTIVE_CONCERN", reason())
        assertFalse(attention.has("tags"))
    }
}
