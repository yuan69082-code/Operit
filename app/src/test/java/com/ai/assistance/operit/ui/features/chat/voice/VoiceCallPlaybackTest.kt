package com.ai.assistance.operit.ui.features.chat.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VoiceCallPlaybackTest {
    @Test fun noSpeechCreatesNoAssistantMessage() = runBlocking {
        assertNull(VoiceCallPlayback().finish())
    }

    @Test fun interruptKeepsOnlyConfirmedWordsAndClosesOnce() = runBlocking {
        val turn = VoiceCallPlayback()
        val first = turn.generated("第一句。")
        turn.completed(first)
        turn.completed(first)
        val second = turn.generated("第二句。")
        turn.started(second)
        turn.generated("第三句。")
        val history = requireNotNull(turn.finish())
        assertTrue(history.startsWith("第一句。\n[通话事件]"))
        assertTrue(history.contains("播放中断"))
        assertFalse(history.contains("第二句"))
        assertFalse(history.contains("第三句"))
        turn.completed(second)
        assertNull(turn.finish())
    }

    @Test fun cancellationBeforeSynthesisDoesNotWaitOrLeakGeneratedText() = runBlocking {
        val turn = VoiceCallPlayback()
        val queued = CompletableDeferred<Boolean>()
        turn.queued(turn.generated("还没开始。"), queued)
        val history = requireNotNull(turn.finish())
        assertTrue(history.contains("未确认播完"))
        assertFalse(history.contains("还没开始"))
        queued.complete(true)
        assertFalse(turn.playedAny)
        assertNull(turn.finish())
    }

    @Test fun playbackFinishedJustBeforeHangupStillCountsExactlyOnce() = runBlocking {
        val turn = VoiceCallPlayback()
        turn.queued(turn.generated("晚安。"), CompletableDeferred(true))
        assertEquals("晚安。", turn.finish())
        assertTrue(turn.playedAny)
        assertNull(turn.finish())
    }

    @Test fun failureAndStopDoNotBecomeSuccessfulPlayback() = runBlocking {
        val turn = VoiceCallPlayback()
        val failed = CompletableDeferred<Boolean>()
        failed.completeExceptionally(IllegalStateException("decode failed"))
        turn.queued(turn.generated("失败句。"), failed)
        turn.queued(turn.generated("停止句。"), CompletableDeferred(false))
        val history = requireNotNull(turn.finish())
        assertFalse(history.contains("失败句"))
        assertFalse(history.contains("停止句"))
        assertFalse(turn.playedAny)
    }

    @Test fun separateUtterancesWithIdenticalTextSurviveInOrder() = runBlocking {
        val turn = VoiceCallPlayback()
        repeat(2) { turn.completed(turn.generated("好。")) }
        assertEquals("好。好。", turn.finish())
    }

    @Test fun toolReceiptsArePreservedWithoutUnplayedProseOrCallControls() {
        val call = """<tool name="read">a</tool>"""
        val result = """<tool_result name="read" status="success"><content>b</content></tool_result>"""
        val raw = "<think>$call</think>未播出。$call\n$result 也未播出。<voice_call_end/>"
        assertEquals("$call\n$result", VoiceCallPlayback.toolHistory(raw))
        assertEquals("", VoiceCallPlayback.toolHistory("<voice_call_quiet/>"))
    }
}
