package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.ArrayDeque;

/** IO producer and analysis consumer. Keep ambient noise out of the speech capacity. */
final class CallAudioBuffer<T> {
    private final ArrayDeque<T> speech = new ArrayDeque<>();
    private T ambient;

    // Returns the rejected/displaced item, whose file the sender must release.
    synchronized T offer(T value, boolean voice) {
        if (voice) {
            if (speech.size() >= 8) return value;
            speech.addLast(value);
        }
        T old = ambient;
        ambient = voice ? null : value;
        return old;
    }

    synchronized T poll() {
        if (!speech.isEmpty()) return speech.removeFirst();
        T value = ambient;
        ambient = null;
        return value;
    }
}
