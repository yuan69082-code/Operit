package com.ai.assistance.operit.ui.features.chat.voice;

/** Shared by the phone and camera screens. Playback does not own the microphone. */
final class CallInputState {
    static boolean pending(boolean recording, boolean voice, boolean pendingTurn, boolean typing) {
        return recording || voice || pendingTurn || typing;
    }

    static boolean continuous(boolean supported, boolean manual, boolean muted) {
        return supported && !manual && !muted;
    }

    static long elapsed(long pcmBytes, boolean paused) {
        // 16 kHz, mono PCM16. Never use the session clock for the send button.
        return paused ? 0L : pcmBytes / 32L;
    }
}
