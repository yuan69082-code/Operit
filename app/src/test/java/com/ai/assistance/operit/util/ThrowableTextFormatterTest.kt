package com.ai.assistance.operit.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThrowableTextFormatterTest {
    @Test fun deepLayoutTraceRetainsAppFramesAndRootWithinTheExistingBudget() {
        val failure = IllegalStateException("LayoutNode should be attached to an owner")
        failure.stackTrace = Array(423) { index ->
            val owner = when (index) {
                200 -> "com.ai.assistance.operit.ui.chat.ReplyScreen"
                201 -> "com.ai.assistance.operit.ui.markdown.ReplyBody"
                422 -> "android.app.ActivityThread"
                else -> "androidx.compose.ui.Layout$index"
            }
            StackTraceElement(owner, "layout", "Layout.kt", index + 1)
        }
        val text = ThrowableTextFormatter.format(failure)
        assertTrue(text.contains("Layout0.layout"))
        assertTrue(text.contains("ReplyScreen.layout"))
        assertTrue(text.contains("ReplyBody.layout"))
        assertTrue(text.contains("ActivityThread.layout"))
        assertEquals(64, text.lineSequence().count { it.startsWith("    at ") })
        assertTrue(text.contains("frames omitted"))
        assertTrue(text.length <= 24_000)
    }

    @Test fun shortTracesAndCausesRemainCompleteAndCharacterLimitStillApplies() {
        val cause = IllegalArgumentException("cause").apply {
            stackTrace = arrayOf(StackTraceElement("example.Cause", "fail", "Cause.kt", 2))
        }
        val failure = IllegalStateException("failure", cause).apply {
            stackTrace = arrayOf(StackTraceElement("example.Entry", "run", "Entry.kt", 1))
        }
        val text = ThrowableTextFormatter.format(failure)
        assertTrue(text.contains("example.Entry.run(Entry.kt:1)"))
        assertTrue(text.contains("Caused by: java.lang.IllegalArgumentException: cause"))
        assertTrue(text.contains("example.Cause.fail(Cause.kt:2)"))
        assertFalse(text.contains("omitted"))
        assertTrue(ThrowableTextFormatter.format(IllegalStateException("x".repeat(100_000)), 512).length <= 512)
    }
}
