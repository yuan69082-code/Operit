package com.ai.assistance.operit.ui.features.chat.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Only the independent recognizer receives a full second of input for short notes.
 * The archive, playback, acoustic measurements and direct uploads keep the recorded PCM. */
internal object VoiceNoteWave {
    /** Consecutive 16 kHz mono PCM windows made by PcmWaveBuffer. Keep just one WAV header. */
    fun join(files: List<java.io.File>): java.io.File {
        if (files.size == 1) return files.single()
        val output = PcmWaveBuffer(checkNotNull(files.first().parentFile))
        val buffer = ByteArray(32 * 1024)
        try {
            for (file in files) {
                check(file.length() > 44 && file.length() % 2L == 0L) { "通话录音片段不完整" }
                file.inputStream().use { input ->
                    check(input.skip(44) == 44L)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(if (read == buffer.size) buffer else buffer.copyOf(read))
                    }
                }
            }
            return output.finish()
        } finally {
            output.reset()
        }
    }

    fun analysisCopy(wav: ByteArray): ByteArray {
        require(wav.size > 44 && wav.size % 2 == 0) { "没有录到完整音频" }
        if (wav.size >= 44 + 32000) return wav
        val padded = wav.copyOf(44 + 32000)
        ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4, padded.size - 8).putInt(40, padded.size - 44)
        return padded
    }
}
