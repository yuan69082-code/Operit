package com.ai.assistance.operit.data.stats

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatTurnUsageTest {
    private fun chat(input: Long, read: Long?, output: Long = 10L) =
        ProviderUsageNormalizer.openAiChatCompletions(JSONObject()
            .put("prompt_tokens", input)
            .put("prompt_tokens_details", JSONObject().put("cached_tokens", read))
            .put("completion_tokens", output))!!

    private fun ChatTurnMeter.send(input: Long, read: Long?) {
        val request = begin()
        request.reported(chat(input, read), 1)
        request.reported(chat(input, read), 1)
        request.finalized(1)
        request.finish(999, 999)
        request.finish(999, 999)
    }

    @Test fun repeatedSnapshotsAndSixToolContinuationsCountExactlyOnce() {
        val meter = ChatTurnMeter()
        meter.send(31825, 10000)
        repeat(6) { meter.send(80000, if (it == 2) null else 70000L) }
        val turn = meter.snapshot()
        assertEquals(7, turn.steps.size)
        assertEquals(511825L, turn.input)
        assertEquals(70L, turn.output)
        assertEquals(360000L, turn.reads)
        assertEquals(6, turn.readReports)
        assertEquals(-1L, turn.messageCache)
    }

    @Test fun singleUnknownAndReportedZeroAreDifferent() {
        val meter = ChatTurnMeter()
        meter.send(54472, null)
        assertEquals(0, meter.snapshot().readReports)
        assertEquals(-1L, meter.snapshot().messageCache)
        val other = ChatTurnMeter()
        other.send(111933, 0)
        assertEquals(1, other.snapshot().readReports)
        assertEquals(0L, other.snapshot().messageCache)
    }

    @Test fun outputOnlyTailPreservesCumulativeReadsAndSeparateWrites() {
        val request = ChatTurnMeter()
        val step = request.begin()
        val start = ProviderUsageNormalizer.anthropic(JSONObject(
            """{"input_tokens":20,"cache_read_input_tokens":60,"cache_creation_input_tokens":20}"""))!!
        step.reported(start, 1)
        step.reported(ProviderUsageNormalizer.anthropic(JSONObject("""{"output_tokens":50}"""))!!, 1)
        step.finalized(1)
        step.finish(777, 888)
        val turn = request.snapshot()
        assertEquals(100L, turn.input)
        assertEquals(60L, turn.messageCache)
        assertEquals(20L, turn.writes)
        assertEquals(50L, turn.output)
    }

    @Test fun unsuccessfulOrUnknownAttemptsCannotDonateUsage() {
        for (success in listOf(2, null)) {
            val meter = ChatTurnMeter()
            val step = meter.begin()
            step.reported(chat(100, 90), 1)
            step.finalized(success)
            step.finish(120, 20)
            assertEquals(-1L, meter.snapshot().messageCache)
            assertEquals(0, meter.snapshot().readReports)
            assertFalse(meter.snapshot().exactInput)
        }
    }

    @Test fun estimatesAndCancellationNeverReplaceCompletedSteps() {
        val meter = ChatTurnMeter()
        meter.send(100, 60)
        val pending = meter.begin()
        pending.reported(chat(1000, 999), 1)
        pending.update(200, 10)
        val partial = meter.snapshot(includeActive = true)
        assertEquals(300L, partial.input)
        assertEquals(60L, partial.reads)
        assertEquals(-1L, partial.messageCache)
        meter.send(100, 20)
        pending.finish(5000, 5000)
        assertEquals(200L, meter.snapshot().input)
        assertEquals(80L, meter.snapshot().messageCache)
    }

    @Test fun explicitReplacementRevokesEarlierPartialCount() {
        val meter = ChatTurnMeter()
        val step = meter.begin()
        step.reported(chat(120, 90), 1)
        step.reported(chat(122, null).copy(completeSnapshot = true), 1)
        step.finalized(1)
        step.finish(122, 10)
        assertEquals(0, meter.snapshot().readReports)
        assertEquals(122L, meter.snapshot().input)
    }

    @Test fun localAccountingZerosDoNotMeasureKVReuse() {
        for (source in listOf(ProviderUsageNormalizer.SOURCE_LLAMA, ProviderUsageNormalizer.SOURCE_MNN)) {
            val meter = ChatTurnMeter()
            val request = meter.begin()
            val billable = ProviderUsageNormalizer.local(80, 5, source)
            request.reported(billable, 1)
            request.finalized(1)
            request.finish(0, 0)
            assertEquals(0L, billable.cachedInputTokens)
            val turn = meter.snapshot()
            assertEquals(80L, turn.input)
            assertEquals(0, turn.readReports)
            assertEquals(0, turn.writeReports)
            assertEquals(-1L, turn.messageCache)
        }
    }
}
