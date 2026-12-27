package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class DailyPoolJournalTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val at = Instant.parse("2026-12-26T16:09:00Z").toEpochMilli()
    private fun evidence(author: String) = JSONObject().put("source", "source-a")
        .put("author", author).put("at", at).put("quote", "蓝伞").put("start", 2)
    private fun draft(vararg authors: String) = JSONObject().put("id", "draft-secret")
        .put("day", "2026-12-27").put("state", "deferred").put("payload", JSONObject()
            .put("title", "蓝伞店改了打烊时间").put("text", "下班过桥取伞时再核对。")
            .put("evidence", JSONArray(authors.map(::evidence))).toString())
        .put("result", JSONObject().put("reason", "还不知道几点关门").toString())

    @Test fun quotesRequireTheSameSourceSpeakerAndUtf16Position() {
        val source = JSONObject().put("author", "user").put("id", "source-a").put("text", "🕕蓝伞")
        assertTrue(poolQuoteMatches(source, evidence("user")))
        assertFalse(poolQuoteMatches(source, evidence("ai")))
        assertFalse(poolQuoteMatches(source, evidence("user").put("start", 1)))
        assertFalse(poolQuoteMatches(source, evidence("user").put("source", "source-b")))
    }

    @Test fun emojiBoundariesAndSourceStampsAreExact() {
        val source = JSONObject().put("author", "user").put("id", "source-a").put("at", at)
            .put("text", "🕕蓝伞")
        val emoji = evidence("user").put("start", 0).put("quote", "🕕")
        assertTrue(poolQuoteMatches(source, emoji))
        assertFalse(poolQuoteMatches(source, emoji.put("quote", "🕕".take(1))))
        assertFalse(poolQuoteMatches(source, emoji.put("start", 1).put("quote", "🕕".takeLast(1))))
        assertFalse(poolQuoteMatches(source, evidence("user").put("start", 2.5)))
        assertFalse(poolQuoteMatches(source, evidence("user").put("at", at - 1)))
        val revised = draft("user").put("day", "2026-12-26")
        assertEquals("用户发言 · 来源于 2026-12-27 · 00:09", poolDraft(revised, zone).source)
    }

    @Test fun onlyMatchingStoredWordsAndCurrentPrivateChatGetAQuoteLabel() {
        val source = JSONObject().put("author", "user").put("chat", "bridge")
        assertEquals("存档发言", poolSourceLabel(source, quoted = true))
        source.put("current_private_chat", "elsewhere")
        assertEquals("存档发言", poolSourceLabel(source, quoted = true))
        source.put("current_private_chat", "bridge")
        assertEquals("存档发言", poolSourceLabel(source, quoted = false))
        assertEquals("存档中的用户原话", poolSourceLabel(source, quoted = true))
        assertEquals("AI 回复", poolSourceLabel(source.put("author", "ai"), quoted = true))
    }

    @Test fun labelsSeparateQuotesAiAndHistoricalAccounts() {
        val card = poolDraft(draft("user"), zone)
        assertEquals("2026-12-27", card.day)
        assertEquals("用户发言 · 00:09", card.source)
        assertEquals("暂缓整理", card.state)
        assertEquals("还不知道几点关门", card.reason)
        assertEquals("用户发言、AI 回复、旧导入记录、工具回执",
            poolDraft(draft("user", "ai", "legacy_record", "tool_result"), zone).source)
        assertEquals("旧导入记录", poolDraft(draft("legacy_record"), zone).source)
        assertEquals("日期未留存", poolStamp(0, zone))
        assertEquals("2026-12-27", poolStamp(at, zone, dateOnly = true))
    }

    @Test fun noLinkForJustAnOverlapOrFailedReceipt() {
        val row = draft("user")
        val saved = JSONObject().put("uuid", "umbrella").put("version", 2).put("saved", true)
        val result = JSONObject().put("receipts", JSONArray().put(saved))
        assertTrue(row.put("result", result.toString()).poolReceipts().isEmpty())
        result.put("saved", true)
        assertTrue(row.put("result", result.toString()).poolReceipts().isEmpty())
        row.put("state", "published")
        assertEquals(listOf(JournalKey("umbrella", 2)), row.put("result", result.toString()).poolReceipts())
        saved.put("version", 2.5)
        assertTrue(row.put("result", result.toString()).poolReceipts().isEmpty())
        saved.put("version", 2).put("saved", false)
        assertTrue(row.put("result", result.toString()).poolReceipts().isEmpty())
    }

    @Test fun importNeedsItsOwnSuccessfulRegistrationEvenIfANewerHeadExists() {
        val row = JSONObject().put("uuid", "umbrella").put("receipt", "import:blue:0").put("published", 3)
        assertNull(row.poolRegistration())
        val saved = JSONObject().put("uuid", "umbrella").put("version", 1).put("receipt", "import:blue:0").put("saved", true)
        assertEquals(JournalKey("umbrella", 1), row.put("result", saved.toString()).poolRegistration())
        assertNull(row.put("result", saved.put("saved", false).toString()).poolRegistration())
        assertNull(row.put("result", saved.put("saved", true).put("receipt", "import:blue:1800").toString()).poolRegistration())
        assertNull(row.put("result", saved.put("receipt", "import:blue:0").put("uuid","other").toString()).poolRegistration())
    }

    @Test fun missingOrDamagedRegistrationCannotOpenAnotherMemory() {
        val row = JSONObject().put("uuid", "umbrella").put("receipt", "")
        val result = JSONObject().put("uuid", "umbrella").put("version", 1).put("saved", true)
        assertNull(row.put("result", result.toString()).poolRegistration())
        assertNull(row.put("result", result.put("receipt", "").toString()).poolRegistration())
        row.put("receipt", "1")
        assertNull(row.put("result", result.put("receipt", 1).toString()).poolRegistration())
        assertNull(row.put("result", "{").poolRegistration())
        assertNull(row.put("result", JSONObject.NULL).poolRegistration())
    }

    @Test fun stalledImportIsNotPresentedAsActiveOrDone() {
        val item = JSONObject().put("id", "item-secret").put("title", "id-secret").put("origin", "id-secret")
            .put("at", 0L).put("state", "pending").put("attempts", 3).put("position", 1800)
            .put("excerpt", "下班过桥取伞。")
        val card = poolItem(item, zone)
        assertEquals("已停止重试", card.state)
        assertFalse(card.title.contains("secret"))
        assertEquals("日期未留存", card.day)
        assertEquals("此前已迁入", migrationStates["already_imported"])
        assertEquals("仍在原批次", migrationStates["in_previous_batch"])
    }
}
