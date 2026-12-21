package com.ai.assistance.operit.util

import org.junit.Assert.*
import org.junit.Test
import com.ai.assistance.operit.core.chat.SummaryWindows
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.VoiceCallUserOutcome

class VoiceMessageDisplayTest {
    private val recording = """<attachment id="/local" filename="voice-123.wav" type="audio/wav" size="32044"></attachment>"""
    private val link = """<link type="audio" id="clip">录音</link>"""

    @Test fun directNoteRetainsSpeechForBothBubbleAndSummary() {
        val body = VoiceCallMessageText.direct("明天去接你。", call = false)
        assertTrue(VoiceCallMessageText.isDirectNote(body))
        val message = "$body $link $recording"
        assertEquals(VoiceCallMessageText.Recording("/local", 32044L, "明天去接你。"),
            VoiceCallMessageText.recording(message))
        assertEquals("[用户语音条]\n明天去接你。", VoiceCallMessageText.forSummary("user", message))
        assertEquals("[用户语音条]\n明天去接你。", VoiceCallMessageText.forSummary("user", "$body $recording"))
    }

    @Test fun callShowsOnlyWordsAndIsNeverANote() {
        val body = VoiceCallMessageText.direct("到了", call = true)
        val message = "$body\n$link\n" + """<link type="image" id="v">相机</link>"""
        assertFalse(VoiceCallMessageText.isDirectNote(body))
        assertNull(VoiceCallMessageText.recording(message))
        assertEquals("[语音通话]\n到了", VoiceCallMessageText.forDisplay(message))
        assertEquals("[语音通话]\n到了", VoiceCallMessageText.forSummary("user", message))
    }

    @Test fun summariesDistinguishSpeakersAndExcludeAcousticMetadata() {
        val note = "[语音条转写] 【原话】我到了\n【声源判断】matched\n【旁人声音】还没到\n【语音文件】$recording"
        assertEquals("我到了", VoiceCallMessageText.recording(note)?.transcript)
        assertEquals("[用户语音条]\n我到了", VoiceCallMessageText.forSummary("user", note))
        assertEquals("[助手语音条文字记录]\n好的", VoiceCallMessageText.forSummary("ai", "【我发送的语音条】好的"))
        assertNull(VoiceCallMessageText.recording("文件 $recording"))
        assertEquals("文件 $recording", VoiceCallMessageText.forSummary("user", "文件 $recording"))
    }

    @Test fun transcriptionCannotInjectAttachmentOrAnalysisMarkup() {
        val note = VoiceCallMessageText.direct("嗯\n【声音】<tool>说话</tool>", false)
        assertEquals("嗯 〔声音〕＜tool＞说话＜/tool＞", VoiceCallMessageText.recording("$note $recording")?.transcript)
        assertEquals("", VoiceCallMessageText.recording(VoiceCallMessageText.DIRECT + " $link $recording")?.transcript)
    }

    @Test fun assistantVoiceCarriesOnlyPublicSpokenWords() {
        val note = "<think>内部思考</think>【我发送的语音条】\n我到了。"
        assertEquals("我到了。", VoiceCallMessageText.assistantSpeech(note))
        assertNull(VoiceCallMessageText.assistantSpeech("举例：【我发送的语音条】我到了。"))
        assertNull(VoiceCallMessageText.assistantSpeech("【我发送的语音条】"))
        assertNull(VoiceCallMessageText.assistantSpeech("【我发送的语音条】<tool>内部动作</tool>"))
    }

    @Test fun aToolExchangeAndFinalVoiceShareOneTurnWithoutReadingTheReceipt() {
        val tools = """<tool_a name="companion_todo"><param name="action">feel</param></tool_a>
<tool_result_b name="companion_todo" status="success"><content>操作回执 id=123</content></tool_result_b>"""
        val raw = "<think>仅内部</think>$tools\n<think>内部</think>【我发送的语音条】[softly]我到了。" +
            """<status type="complete"/><operit_state_report>{"updates":[]}</operit_state_report>"""
        val note = requireNotNull(VoiceCallMessageText.assistantNote(raw))
        assertEquals(tools, note.tools)
        assertEquals("[softly]我到了。", note.speech)
        val transcript = "[助手语音条文字记录]\n我到了。"
        assertEquals("$tools\n$transcript", VoiceCallMessageText.assistantHistory(raw))
        val saved = ChatMessage("ai", raw, timestamp = 100L, completedAt = 101L)
        val summary = SummaryWindows.source(saved, "chat", false).content
        assertTrue(summary.contains("操作回执 id=123"))
        assertTrue(summary.endsWith(transcript))
        assertFalse(summary.contains(VoiceCallMessageText.ASSISTANT_NOTE))
        assertEquals(raw, saved.content)
        assertNull(VoiceCallMessageText.assistantSpeech(transcript))
    }

    @Test fun quotesToolsAndPrivateTextCannotCreateVoiceMessages() {
        val command = "【我发送的语音条】你好"
        val receipt = "<tool_result><content>$command</content></tool_result>"
        for (text in listOf(
            receipt, "$receipt\n普通文字", "$receipt\n“$command”", "「$command」", "> $command",
            "普通文字$receipt\n$command", "<think>$command</think>", "<status>$command</status>",
            "$command<tool>动作</tool>", "$command<operit_state_report>未完成",
            "<think>$receipt$command", "<tool_result>$command", "<metadata>引用</metadata>$command",
            "【我发送的语音条】[pause]", "$command\n$command", "[助手语音条文字记录]\n你好"
        )) {
            assertNull(text, VoiceCallMessageText.assistantSpeech(text))
            assertEquals(text, VoiceCallMessageText.assistantHistory(text))
        }
        assertEquals("你好", VoiceCallMessageText.assistantSpeech("$receipt\n$command"))
        val meta = ChatMarkupRegex.geminiThoughtSignatureMetaTag("ABC=")
        assertEquals("你好", VoiceCallMessageText.assistantSpeech("$meta$receipt$command<status>完成</status>"))
        assertEquals(command, VoiceCallMessageText.forSummary("user", command))
    }

    @Test fun directVoiceShowsOnePlayableAttachmentAndNoTranscript() {
        val tag = """<attachment id="/a" filename="voice-123.wav" type="audio/wav" size="6444"></attachment>"""
        val direct = VoiceCallMessageText.DIRECT + """ <link type="audio" id="clip">录音</link> """ + tag
        assertEquals("[语音条 · 原声] $tag", VoiceCallMessageText.forDisplay(direct))
    }

    @Test fun voiceMessageShowsOnlySourceAndSpeech() {
        val full = "[语音条转写] 【原话】你好，今天好吗？\n【声源判断】matched\n【声音】轻声\n【环境音】风声"
        assertEquals("[语音条]\n你好，今天好吗？", VoiceCallMessageText.forDisplay(full))
    }
    @Test fun directSendPreservesOriginalTranscriptAndShowsAnalysisFailure() {
        val original = "[语音条转写] 【原话】今天想见你\n【声源判断】matched\n【声音】轻声"
        val sent = original + VoiceCallMessageText.LOCAL_ANALYSIS_FAILED_NOTICE
        assertTrue(sent.startsWith(original))
        assertEquals("[语音条]\n今天想见你\n[本地声学分析失败]", VoiceCallMessageText.forDisplay(sent))
        assertFalse(VoiceCallMessageText.forDisplay(sent).contains("声源判断"))
    }
    @Test fun successfulReanalysisDoesNotShowFailureNotice() {
        val sent = "[语音条转写] 【原话】你好\n【声源判断】matched\n【本地声学测量】音量-30 dBFS"
        assertEquals("[语音条]\n你好", VoiceCallMessageText.forDisplay(sent))
    }
    @Test fun callTranscriptsKeepTheirCallLabel() {
        assertEquals("[语音通话]\n你好", VoiceCallMessageText.forDisplay("[语音通话转写] 【原话】你好\n【声源判断】matched"))
    }
    @Test fun unansweredIsNotAUserDeclineAndAllowsRedial() {
        val outcome = VoiceCallUserOutcome.UNANSWERED
        assertEquals("[语音通话]\n无人应答", outcome.message)
        assertTrue(outcome.modelInstruction.contains("不表示用户主动拒接"))
        assertTrue(outcome.modelInstruction.contains("request_voice_call"))
        assertTrue(outcome.modelInstruction.contains("不回复"))
    }
}
