package com.ai.assistance.operit.api.voice

/** Captured before the player is flushed. Never infer a word boundary from a time ratio. */
data class CallSpeechProgress(val elapsedMillis: Long, val confirmedPrefix: String = "")

interface CallProgressSource {
    val callProgress: CallSpeechProgress?
}

internal fun CallPlaybackClock.snapshot(): CallSpeechProgress? =
    elapsedMillis().takeIf { it > 0L }?.let { CallSpeechProgress(it) }
