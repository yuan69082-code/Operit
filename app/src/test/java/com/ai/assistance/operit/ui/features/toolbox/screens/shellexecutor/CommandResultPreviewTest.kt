package com.ai.assistance.operit.ui.features.toolbox.screens.shellexecutor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CommandResultPreviewTest {
    @Test fun resultSummaryShowsTheFirstThreeLinesWithoutChangingStoredOutput() {
        val output = "第一行\n第二行\n第三行\n第四行"
        assertEquals("第一行\n第二行\n第三行…", commandResultPreview(output, "错误输出"))
        assertEquals("第一行\n第二行\n第三行\n第四行", output)
    }

    @Test fun standardErrorCanBeReadWithoutStandardOutputAndEmptyStaysEmpty() {
        assertEquals("查询未成功", commandResultPreview("", "查询未成功\n"))
        assertEquals("", commandResultPreview("\n ", ""))
        assertEquals("一\n二", commandResultPreview("一\r\n二", ""))
    }

    @Test fun clippedUnicodeDoesNotLeaveHalfAnEmoji() {
        val output = "蓝".repeat(359) + "☀️" + "🗺".repeat(500)
        val atBoundary = "蓝".repeat(359) + "🗺"
        val preview = commandResultPreview(atBoundary, "")
        assertEquals("蓝".repeat(359) + "…", preview)
        assertFalse(commandResultPreview(output, "").last().isHighSurrogate())
    }
}
