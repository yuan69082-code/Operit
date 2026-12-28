package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.ui.features.settings.screens.PrivateRecordReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LifeOriginTest {
    private val at = 1798905540000L
    private val chat = "solo"
    private val role = "A"
    private fun source(kind: String, locator: JSONObject, text: String = "当时的片段🌱") = JSONObject()
        .put("id", "material:one").put("owner", role).put("author", "user").put("status", "retrieved")
        .put("type", kind).put("locator", locator).put("at", at).put("text", text)

    private fun origin(row: JSONObject) = requireNotNull(SubjectOrigins.origin(row, role, chat))
    private fun route(row: JSONObject) = requireNotNull(PrivateRecordReference.read(role, row)?.external)
    private fun message() = source("saved_chat_excerpt", JSONObject().put("chat_id", chat).put("message_id", 77L)
        .put("variant", 1).put("start", 150))

    @Test fun transferredQuotesKeepOriginalTextWithoutClaimingTheNewAuthor() {
        val item = message()
        val loc = item.getJSONObject("locator").put("assistant_message", true).put("start", 0)
        val text = item.getString("text")
        for (id in listOf(-17L, 71L)) {
            loc.put("message_id", id)
            for (author in listOf("unknown", "prior-owner")) {
                val ref = route(origin(item.put("author", author)))
                val content = requireNotNull(ref.message(chat, id, at, 1, 0, author, text)).getJSONObject("content")
                assertEquals(author, content.getString("author"))
                assertEquals(text, content.getString("text"))
                assertNull(ref.message(chat, id, at, 1, 0, role, text))
                assertNull(ref.message(chat, id, at, 1, 0, "user", text))
                assertNull(ref.message("Y", id, at, 1, 0, author, text))
                assertNull(ref.message(chat, id, at, 0, 0, author, text))
                assertNull(ref.message(chat, id, at, 1, 0, author, "改变了文本"))
            }
            val legacy = route(origin(item.put("author", role)))
            val result = requireNotNull(legacy.message(chat, id, at, 1, 0, "unknown", text)).getJSONObject("content")
            assertTrue(result.getString("notice").contains("未核实"))
            assertEquals("unknown", result.getString("author"))
        }
    }

    private fun input(text: String, direct: Boolean = false, alter: (JSONObject, JSONObject) -> Unit = { _, _ -> }): JSONObject {
        val window = "id:with:colons"
        val saved = JSONObject().put("id", "message:$window:user:$at").put("contact_at", at).put("author", "user")
            .put("chat", window).put("recipient", role).put("source_chat", window).put("source", "user_message")
            .put("detail", text.take(240))
        if (text.length >= 240) saved.put("contact_digest", InnerStructure.hash(text))
        val event = if (direct) saved else JSONObject(saved.toString()).apply {
            remove("contact_digest")
            remove("contact_at")
            put("id", "input:abc").put("author", JSONObject.NULL).put("message_source_at", at)
        }
        val id = event.getString("id")
        val frame = InternalStateFrame("state-frame:abc", role, window, 1, at + 70, setOf(id), emptyMap(), 1)
        val binding = JSONObject().put("hash", InnerStructure.hash(event)).put("source", "user_message")
        val adopted = JSONObject().put("owner", role).put("source_chat", window).put("at", at + 90)
            .put("storage_kind", "experience").put("id", "tea").put("version", 1)
            .put("content", JSONObject().put("bindings", JSONObject().put(id, binding)))
        alter(saved, event)
        val events = JSONArray().put(saved)
        if (!direct) events.put(event)
        SubjectOrigins.bind(adopted, frame, events)
        return SubjectOrigins.changes(adopted).single().getJSONObject("origin")
    }

    @Test fun matchingInputUsesContactTimeAndOnlyOneExactVisibleText() {
        val text = "上次那杯茶"
        for (direct in listOf(false, true)) {
            val pointer = input(text, direct)
            assertFalse(pointer.toString().contains(text))
            val ref = route(pointer)
            assertEquals(at, ref.sourceAt)
            val result = requireNotNull(ref.input(sequenceOf("同毫秒另一个话题", text)))
            assertEquals(text, result.getJSONObject("content").getString("text"))
            assertEquals(at, result.getLong("at"))
            assertNull(ref.input(sequenceOf(text, text)))
            assertNull(ref.input(sequenceOf("已编辑")))
        }
    }

    @Test fun inputCannotBeGuessedFromPreviewWindowOrFrameTime() {
        val prefix = "茶".repeat(240)
        val text = prefix + "后续"
        val ref = route(input(text))
        assertNull(ref.input(sequenceOf(prefix + "另一个结尾")))
        assertNotNull(ref.input(sequenceOf(text)))
        fun missing(alter: (JSONObject, JSONObject) -> Unit) =
            assertNull(PrivateRecordReference.read(role, input(text, alter = alter)))
        missing { saved, _ -> saved.remove("contact_digest") }
        missing { saved, _ -> saved.put("source_chat", "elsewhere") }
        missing { saved, _ -> saved.put("author", "A") }
        missing { _, event -> event.remove("message_source_at") }
        missing { _, event -> event.put("recipient", "B") }
        missing { _, event -> event.put("source", "wake") }
        missing { _, event -> event.put("extra", true) }
    }

    @Test fun studyExcerptDoesNotClaimWordsBeyondTheRecordedSpan() {
        val text = "字".repeat(800)
        val ref = route(origin(source("saved_study_reply", JSONObject().put("book", "b").put("reply_id", "n"), text)))
        val note = JSONObject().put("id", "n").put("author", "user").put("at", at).put("text", text + "未被引用")
        val reply = ref.study(JSONObject().put("id", "b").put("notes", JSONArray().put(note)))
        assertEquals(text, requireNotNull(reply).getJSONObject("content").getString("text"))
        assertFalse(reply.toString().contains("未被引用"))
        val counterfeit = message().put("type", "some_other_index")
        counterfeit.getJSONObject("locator").put("kind", "message").put("id", "77").put("version", at)
        assertNull(PrivateRecordReference.read(role, origin(counterfeit)))
    }

    @Test fun originalStudyNoteIsNotEvidenceOfAReplyAndDoesNotSplitAnEmoji() {
        val prefix = "甲".repeat(799) + "🌱"
        val text = prefix + "没有交付的后文"
        val n = JSONObject().put("reply_id", "n").put("book", "b").put("author", "user")
            .put("at", at).put("text_excerpt", StudyAnnotations.excerpt(text))
        val material = StudyAnnotations.material(role, n)
        assertEquals("saved_study_note", material.getString("type"))
        assertEquals("note_saved", material.getString("save_state"))
        assertEquals(prefix, material.getString("text"))
        val pointer = origin(material)
        val original = route(pointer)
        assertEquals("study_note", original.kind)
        assertFalse(PrivateRecordReference.revisionLabel(original.kind, at).contains("版"))
        val record = JSONObject().put("id", "n").put("author", "user").put("at", at).put("text", text)
        val book = JSONObject().put("id", "b").put("notes", JSONArray().put(record))
        val displayed = requireNotNull(original.study(book))
        assertEquals(prefix, displayed.getJSONObject("content").getString("text"))
        assertNull(original.study(book.apply { record.put("text", text.replace("🌱", "🌿")) }))
        assertNull(PrivateRecordReference.read("B", pointer))
        val reply = StudyAnnotations.material(role, n.put("reply_to", "old").put("author", role))
        assertEquals("reply_saved", reply.getString("save_state"))
        assertEquals("study_reply", route(origin(reply)).kind)
        assertEquals("old", reply.getJSONObject("locator").getString("reply_to"))
    }

    @Test fun olderWholeSurrogatePairsVerifyOnlyTheDeliveredSpan() {
        val text = "🌱".repeat(400)
        val old = route(origin(source("saved_study_reply", JSONObject().put("book", "b").put("reply_id", "n"), text)))
        val note = JSONObject().put("id", "n").put("author", "user").put("at", at).put("text", text + "还有后文")
        val page = requireNotNull(old.study(JSONObject().put("id", "b").put("notes", JSONArray().put(note))))
        assertEquals(text, page.getJSONObject("content").getString("text"))
        assertFalse(page.toString().contains("还有后文"))
    }

    @Test fun reservedWakeMessageKeysCanBeOpenedWithoutRelaxingOtherCoordinates() {
        val item = message()
        val key = -8_750_132_983_758_249_644L
        val locator = item.getJSONObject("locator").put("message_id", key).put("start", 0)
        item.put("author", role)
        val ref = route(origin(item))
        assertNotNull(ref.message(chat, key, at, 1, 0, role, item.getString("text")))
        assertNull(ref.message(chat, -key, at, 1, 0, role, item.getString("text")))
        assertNull(ref.message(chat, key, at, 1, 0, "user", item.getString("text")))
        assertNull(PrivateRecordReference.read(role, origin(item.put("author", "user"))))
        item.put("author", role)
        for (bad in listOf("0", "-0", "+7", "-07", "1E8", Long.MIN_VALUE.toString())) {
            locator.put("message_id", bad)
            assertNull(PrivateRecordReference.read(role, origin(item)))
        }
    }

    @Test fun privateMessageRequiresVariantOffsetDigestAndOwnerWithoutCopyingTheText() {
        val source = message()
        val pointer = origin(source)
        val ref = route(pointer)
        val fragment = source.getString("text")
        assertFalse(pointer.toString().contains(fragment))
        val displayed = ref.message(chat, 77L, at, 1, 150, "user", fragment + "不应显示的后半段")
        assertEquals(fragment, requireNotNull(displayed).getJSONObject("content").getString("text"))
        assertNull(ref.message(chat, 77L, at, 0, 150, "user", fragment))
        assertNull(ref.message(chat, 77L, at, 1, 151, "user", fragment))
        assertNull(ref.message(chat, 77L, at, 1, 150, "user", "改过的片段🌱"))
        assertNull(ref.message("other", 77L, at, 1, 150, "user", fragment))
        assertNull(ref.message(chat, 77L, at, 1, 150, "A", fragment))
        assertNull(PrivateRecordReference.read("B", pointer))
        assertNull(SubjectOrigins.origin(source, role, "other"))
        assertFalse(PrivateRecordReference.revisionLabel("message", at).contains("版"))
        assertEquals("第 2 版", PrivateRecordReference.revisionLabel("thought", 2))
    }

    @Test fun strongerRoutesDoNotDuplicateLegacyReceiptsOrGrantAnUnverifiableRead() {
        val source = message()
        val now = origin(source)
        source.getJSONObject("locator").remove("variant")
        val legacy = origin(source)
        assertNull(PrivateRecordReference.read(role, legacy))
        fun identity(row: JSONObject) = SubjectOrigins.event(chat, "frame", "surfaced", "PROVIDED", at, row).getString("id")
        assertEquals(identity(legacy), identity(now))
        assertNull(PrivateRecordReference.read(role, now.put("private_original_omitted", true)))
    }

    @Test fun firstOutputAndAdoptedConcernPointBackToTheSameReplyInItsOwnBook() {
        val text = "给书中这段的回信"
        val item = source("saved_study_reply", JSONObject().put("book", "book").put("reply_id", "r"), text)
        val id = item.getString("id")
        val frame = InternalStateFrame("frame", role, chat, 1, at, emptySet(), emptyMap(), 1, materialSources = mapOf(id to item.toString()))
        val delivery = SubjectOrigins.delivered(frame, at + 1).single()
        val adopted = JSONObject().put("storage_kind", "direction").put("id", "d").put("version", 2)
            .put("owner", role).put("source_chat", chat).put("at", at + 2)
            .put("content", JSONObject().put("bindings", JSONObject().put(id, JSONObject().put("snapshot", item))))
        SubjectOrigins.bind(adopted, frame)
        val change = SubjectOrigins.changes(adopted).single()
        assertEquals("direction", change.getJSONObject("target").getString("kind"))
        val ref = route(change.getJSONObject("origin"))
        assertEquals(ref, route(delivery.getJSONObject("origin")))
        val note = JSONObject().put("id", "r").put("at", at).put("text", text).put("author", "user").put("version", "v2")
        val book = JSONObject().put("notes", JSONArray().put(note)).put("id", "other")
        assertNull(ref.study(book))
        book.put("id", "book")
        assertEquals("v2", ref.study(book)?.getString("chapter_version"))
        note.put("text", "后来的修订")
        assertNull(ref.study(book))
    }

    @Test fun memoryRevisionAndProfileNeverSubstituteOneAnother() {
        val locator = JSONObject().put("tool", "companion_memory").put("uuid", "m").put("revision", 3)
        val daily = route(origin(source("memory_record", locator)))
        assertEquals("daily", daily.container)
        assertNull(daily.memory("m", 4, at, "当前版本", false))
        assertNull(daily.memory("other", 3, at, "另一个原件", true))
        val result = daily.memory("m", 3, at, "当时的版本", true)
        assertEquals("当时的版本", result?.getJSONObject("content")?.getString("text"))
        locator.put("tool", "get_memory_by_title").put("profile", "private-profile")
        val legacy = route(origin(source("memory_record", locator)))
        assertEquals(InnerStructure.hash("private-profile"), legacy.container)
        assertNotEquals(daily, legacy)
    }

    @Test fun wakingAssociationOpensOnlyTheActualNoteAndRespectsWithdrawal() {
        val dream = JSONObject().put("owner", role).put("kind", "dream_process").put("id", "dream:night").put("version", 7)
        val part = JSONObject().put("owner", role).put("source_chat", chat).put("parent", "turn")
            .put("kind", "waking").put("storage_kind", "activity_part").put("id", "turn:waking:1")
            .put("version", 1).put("activity_id", "turn").put("at", at).put("origins", JSONArray().put(dream))
            .put("content", JSONObject().put("text", "醒后的感想").put("private_note", "不能带出"))
        val parent = JSONObject().put("id", "turn").put("owner", role).put("parent", "private").put("source_chat", chat)
        val event = SubjectOrigins.changes(part).single()
        val ref = route(event.getJSONObject("target"))
        assertNull(PrivateRecordReference.read(role, event.getJSONObject("origin")))
        assertEquals("waking_note", event.getString("kind"))
        val result = requireNotNull(ref.activity(part, parent))
        assertFalse(result.toString().contains("不能带出"))
        assertEquals("醒后的感想", result.getJSONObject("content").getString("text"))
        assertNull(ref.activity(part, parent.put("source_chat", "other")))
        assertNull(ref.activity(part.put("withdrawn", true), parent.put("source_chat", chat)))
        assertNull(ref.activity(part.put("withdrawn", false).put("version", 2), parent))
    }
}
