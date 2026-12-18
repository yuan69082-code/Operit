package com.ai.assistance.operit.util

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VoiceTranscriptStreamTest {
    private val audio = """<link type="audio" id="id">原声</link>"""
    private val file = """<attachment id="/local" filename="voice-123.wav" type="audio/wav" size="32044"></attachment>"""

    @Test fun everySplitKeepsCaptionOnTheUserRecordingAndOutOfSpeech() = runBlocking {
        val reply = "【我发送的语音条】我在听。"
        val response = "<voice_transcript>嗯，我回来了。</voice_transcript>" + reply
        val original = VoiceCallMessageText.DIRECT + " $audio $file"
        for (split in 0..response.length) {
            val updates = mutableListOf<String?>()
            val stream = VoiceTranscriptStream { updates.add(it) }
            val visible = stream.append(response.take(split)) + stream.append(response.drop(split)) + stream.finish()
            assertEquals(reply, visible)
            assertEquals(listOf("嗯，我回来了。"), updates)
            val stored = VoiceCallMessageText.withTranscript(original, updates.single(), false)
            assertTrue(stored.endsWith("$audio $file"))
            assertEquals("嗯，我回来了。", VoiceCallMessageText.recording(stored)?.transcript)
            assertEquals("[用户语音条]\n嗯，我回来了。", VoiceCallMessageText.forSummary("user", stored))
        }
    }

    @Test fun callCaptionArrivesBeforeReplyAndControlTagsAreIntact() = runBlocking {
        val original = VoiceCallMessageText.DIRECT_CALL + "\n" + audio
        var stored = original
        val stream = VoiceTranscriptStream { stored = VoiceCallMessageText.withTranscript(original, it, true) }
        for (c in "<voice_transcript>晚安</voice_transcript>") assertEquals("", stream.append(c.toString()))
        assertEquals("[语音通话]\n晚安", VoiceCallMessageText.forDisplay(stored))
        val reply = "好梦。<voice_call_end/>"
        assertEquals(reply, stream.append(reply) + stream.finish())
        assertEquals("[语音通话]\n晚安", VoiceCallMessageText.forSummary("user", stored))
    }

    @Test fun rollbackRetractsAProvisionalCaptionAndRestoresAPartialTag() = runBlocking {
        val updates = mutableListOf<String?>()
        val stream = VoiceTranscriptStream { updates.add(it) }
        stream.append("<voice_tran")
        stream.savepoint("start")
        stream.append("script>旧词</voice_transcript>")
        stream.rollback("start")
        stream.append("script>新")
        stream.savepoint("mid")
        stream.append("词")
        stream.rollback("mid")
        assertEquals("收到", stream.append("话</voice_transcript>收到") + stream.finish())
        assertEquals(listOf("旧词", null, "新话"), updates)
    }

    @Test fun absentEmptyMalformedAndTruncatedCaptionsNeverInventWords() = runBlocking {
        for (field in listOf("", "<voice_transcript></voice_transcript>",
            "<voice_transcript><tool>内部</tool></voice_transcript>", "<voice_transcript>被截断")) {
            val stream = VoiceTranscriptStream { fail("unexpected caption") }
            assertEquals("你好", stream.append("你好$field") + stream.finish())
        }
    }

    @Test fun thoughtExamplesAndDuplicatesCannotOverwriteSpokenWords() = runBlocking {
        val updates = mutableListOf<String?>()
        val stream = VoiceTranscriptStream { updates.add(it) }
        val thought = "<think><voice_transcript>示例</voice_transcript></think>"
        val reply = "<voice_transcript>好</voice_transcript>嗯<voice_transcript>重复</voice_transcript>"
        val output = StringBuilder()
        for (c in thought + reply) output.append(stream.append(c.toString()))
        assertEquals(thought + "嗯", output.toString() + stream.finish())
        assertEquals(listOf("好"), updates)
    }
}
