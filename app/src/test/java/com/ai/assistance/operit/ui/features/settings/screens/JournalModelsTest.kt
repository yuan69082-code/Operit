package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class JournalModelsTest {
    private val key = JournalKey("umbrella", 2)
    @Test fun bothHistoryShapesPreserveTheirOwnWordsOrFailClosed() {
        val local = JSONObject("""{"version":2,"uuid":"umbrella","title":"蓝伞","content":"取伞要发票",
            "daily_metadata":{"daily:actor":"a","daily:kind":"commitment","daily:protected":"true"}}""")
        val memory = requireNotNull(journalHistoryMemory("a", key, local))
        assertEquals("取伞要发票", memory.getString("text"))
        assertTrue(memory.getBoolean("protected"))
        assertEquals("commitment", memory.getString("kind"))
        assertNull(journalHistoryMemory("b", key, local))
        assertNull(journalHistoryMemory("a", key, JSONObject(local.toString()).put("version", 2.5)))
        assertNull(journalHistoryMemory("a", key.copy(uuid = "other"), local))
        assertNull(journalHistoryMemory("a", key.copy(version = 3), local))
        val backup = JSONObject("""{"version":2,"memory":{"title":"蓝伞","text":"失物招领处"}}""")
        assertEquals("失物招领处", journalHistoryMemory("a", key, backup)?.getString("text"))
        val receipt = JSONObject().put("saved", true).put("uuid", key.uuid).put("version", key.version)
        backup.put("receipt", receipt)
        assertEquals("失物招领处", journalHistoryMemory("a", key, backup)?.getString("text"))
        for ((field, value) in listOf("saved" to false, "uuid" to "other", "version" to 3,
            "version" to 2.5, "actor" to "b")) {
            val bad = JSONObject(backup.toString())
            bad.getJSONObject("receipt").put(field, value)
            assertNull(journalHistoryMemory("a", key, bad))
        }
        backup.getJSONObject("memory").remove("text")
        assertNull(journalHistoryMemory("a", key, backup))
    }

    @Test fun onlyAVisibleOwnedMemoryWithARealRevisionCanBeOpened() {
        val source = JSONObject("""{"owner":"a","kind":"memory","version":2,"id":"umbrella"}""")
        assertEquals(key, JournalKey.fromOrigin("a", source))
        assertNull(JournalKey.fromOrigin("b", source))
        assertFalse(visibleJournalOrigin("a", "one", JSONObject(source.toString()).put("local_chat", "two")))
        listOf("withdrawn", "private_original_omitted", "private_material_omitted").forEach {
            assertNull(JournalKey.fromOrigin("a", JSONObject(source.toString()).put(it, true)))
        }
        assertNull(JournalKey.fromOrigin("a", JSONObject(source.toString()).put("parent", "group:g")))
        for (version in listOf(0, -1, 1.2, "2", 4294967298L)) assertNull(JournalKey.fromOrigin("a", source.put("version", version)))
    }

    @Test fun routedReferencesDoNotReplaceADifferentChatOrLegacyLibraryWithADailyRecord() {
        val source = JSONObject("""{"owner":"a","kind":"memory","version":2,"id":"umbrella"}""")
        val route = JSONObject().put("chat", "A-chat").put("store", "daily")
        source.put("route", route)
        assertEquals(key, JournalKey.fromOrigin("a", source, "A-chat"))
        assertNull(JournalKey.fromOrigin("a", source, "other"))
        assertNull(JournalKey.fromOrigin("a", source))
        route.put("store", "a".repeat(64))
        assertNull(JournalKey.fromOrigin("a", source, "A-chat"))
        source.put("route", JSONObject.NULL)
        assertNull(JournalKey.fromOrigin("a", source, "A-chat"))
    }

    @Test fun dateAndLegacyDisplayDoNotAlterStoredTitleOrRealWords() {
        val zone = ZoneId.of("Asia/Shanghai")
        val row = JSONObject("""{"uuid":"umbrella","version":2,"title":"过桥〔历史 f1a2345678:0〕","source_at":0,
            "recorded_at":1798273200000,"excerpt":"历史迁入，原编号 old；原日期不详；旧记录的陈述，不是今天新发生或新确认的事实。\n看蓝伞",
            "kind":"fact","state":"uncertain","retention":"cold"}""")
        val before = row.toString()
        val entry = journalEntry(row, zone)
        assertEquals("过桥", entry.title)
        assertEquals("看蓝伞", entry.body)
        assertTrue(entry.archived && entry.legacy)
        assertTrue(entry.quote.isEmpty())
        assertEquals("日期未留存", entry.date)
        assertTrue(entry.recorded.startsWith("2026年12月26日"))
        assertEquals(before, row.toString())
        assertEquals("过桥〔历史记忆〕", journalTitle("过桥〔历史记忆〕"))
        assertEquals("历史迁入，原编号 123\n另一行", journalText("历史迁入，原编号 123\n另一行"))
    }
}
