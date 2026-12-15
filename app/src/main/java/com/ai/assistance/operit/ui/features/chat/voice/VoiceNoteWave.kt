package com.ai.assistance.operit.ui.features.chat.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Only the independent recognizer receives a full second of input for short notes.
 * The archive, playback, acoustic measurements and direct uploads keep the recorded PCM. */
internal object VoiceNoteWave {
    fun analysisCopy(wav: ByteArray): ByteArray {
        require(wav.size > 44 && wav.size % 2 == 0) { "没有录到完整音频" }
        if (wav.size >= 44 + 32000) return wav
        val padded = wav.copyOf(44 + 32000)
        ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4, padded.size - 8).putInt(40, padded.size - 44)
        return padded
    }
}
