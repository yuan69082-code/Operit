package com.ai.assistance.operit.api.chat

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StateReportRepairProgressTest {
    private val failure = IllegalArgumentException("same rule")
    private fun lookup(id: String, offset: Int = 0) = JSONObject()
        .put("section", "source").put("id", id).put("offset", offset)

    @Test fun onlyCompleteAdjacentRunsStop() {
        for (pattern in listOf("A", "AB", "ABC", "ABCDE", "ABCDEFG", "ABACBC")) {
            val progress = StateReportRepairProgress()
            (pattern + pattern).dropLast(1).forEach {
                assertFalse(progress.rejected("frame", it.toString(), failure))
            }
            assertTrue(progress.rejected("frame", pattern.last().toString(), failure))
        }
    }

    @Test fun newCorrectionOrDiagnosticKeepsGoing() {
        val progress = StateReportRepairProgress()
        repeat(50) { n ->
            assertFalse(progress.rejected("frame", "same", IllegalArgumentException("field $n")))
        }
        repeat(50) { n ->
            assertFalse(progress.rejected("frame", "change $n", failure))
        }
    }

    @Test fun aReadSeparatesRejectedDraftsAndChangedProofSeparatesReads() {
        val progress = StateReportRepairProgress()
        repeat(12) { version ->
            assertFalse(progress.rejected("frame", "draft", failure))
            assertFalse(progress.read("frame", lookup("one"), "revision $version"))
        }
        assertFalse(progress.rejected("frame", "draft", failure))
        assertTrue(progress.read("frame", lookup("one"), "revision 11"))
    }

    @Test fun identicalExcerptCanComeFromDifferentPagesSourcesOrFrames() {
        val progress = StateReportRepairProgress()
        assertFalse(progress.read("f", lookup("one"), "excerpt"))
        assertFalse(progress.read("f", lookup("one", 1), "excerpt"))
        assertFalse(progress.read("f", lookup("two", 1), "excerpt"))
        assertFalse(progress.read("g", lookup("two", 1), "excerpt"))
        assertTrue(progress.read("g", lookup("two", 1), "excerpt"))
        assertFalse(StateReportRepairProgress().read("g", lookup("two", 1), "excerpt"))
    }

    @Test fun alternatingUnchangedReadsStop() {
        val progress = StateReportRepairProgress()
        for (id in listOf("one", "two", "one")) {
            assertFalse(progress.read("f", lookup(id), id))
        }
        assertTrue(progress.read("f", lookup("two"), "two"))
    }
}
