package com.ai.assistance.operit.core.chat

import com.ai.assistance.operit.data.model.ChatMessage
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class SegmentedSummaryYearTest {
    @Test fun conversationCanCrossNewYearWithoutRedatingNarrativeEvents() {
        fun stamp(text: String) = LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val from = stamp("2026-12-31T23:57")
        val to = stamp("2027-01-01T00:02")
        val messages = listOf(ChatMessage("user", "甲", timestamp = from), ChatMessage("ai", "乙", timestamp = to))
        val summary = SegmentedSummary.segments(
            "§ 起#1 止#2｜已结束｜核对记录\n时间：无效\n内容：11月2号相识。原话“6月23号”。",
            "chat-a", messages, emptyList()).single()
        assertTrue(summary.contains("时间：2026-12-31 23:57 到 2027-01-01 00:02"))
        assertEquals(1, summary.lines().count { it.startsWith("时间：") })
        assertTrue(summary.contains("内容：11月2号（年份待核对）相识。原话“6月23号”。"))
        assertEquals(SegmentedSummary.Index("chat-a", from, to), SegmentedSummary.index(summary))
    }
}
