package com.ai.assistance.operit.ui.features.chat.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class VoiceNoteWaveTest {
    @Test fun shortAnalysisKeepsEverySampleAndDoesNotAlterTheOriginal() {
        val original = ByteArray(44 + 3200) { it.toByte() }
        val before = original.clone()
        val padded = VoiceNoteWave.analysisCopy(original)
        val header = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(32044, padded.size)
        assertEquals(32036, header.getInt(4))
        assertEquals(32000, header.getInt(40))
        assertArrayEquals(before, original)
        assertArrayEquals(before.copyOfRange(44, before.size), padded.copyOfRange(44, before.size))
        assertTrue(padded.drop(before.size).all { it == 0.toByte() })
        val longNote = ByteArray(64044)
        assertSame(longNote, VoiceNoteWave.analysisCopy(longNote))
    }

    @Test(expected = IllegalArgumentException::class)
    fun headerOnlyIsNotARecording() {
        VoiceNoteWave.analysisCopy(ByteArray(44))
    }

    @Test fun uncertainSyllableRemainsEvidenceButNotAUserInstruction() {
        val word = VoiceCallAnalysisResult.Utterance("caller", "嗯", "", "", "", "", "", "")
        val note = VoiceCallAnalysisResult("uncertain", "", listOf(word), "", "", false, "")
        assertTrue(note.hasVoiceNoteContent)
        assertTrue(note.voiceNoteContext().contains("原话：嗯"))
        assertFalse(note.voiceNoteContext().contains("【原话】嗯"))
        assertTrue(note.copy(speakerMatch = "matched").voiceNoteContext().contains("【原话】嗯"))
        assertFalse(note.copy(utterances = emptyList()).hasVoiceNoteContent)
    }
}
