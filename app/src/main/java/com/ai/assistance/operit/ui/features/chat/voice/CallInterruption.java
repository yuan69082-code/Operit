package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.Locale;

/** One sample per 32 ms of local VAD, never based on the volume meter. */
final class CallInterruption {
    private long playback;
    private long candidate;
    private int speech;
    private int gap;

    void reset() {
        candidate = playback = 0;
        speech = gap = 0;
    }

    boolean sample(long playing, boolean voiced) {
        if (playing != playback) {
            playback = playing;
            speech = gap = 0;
        }
        if (playing == 0 || candidate == playing) return false;
        if (!voiced) {
            if (++gap > 3) speech = 0;
            return false;
        }
        gap = 0;
        if (++speech < 16) return false;
        candidate = playing;
        return true;
    }

    long candidate() { return candidate; }

    static boolean current(long captured, long playing, boolean muted, boolean manual) {
        return captured > 0 && captured == playing && !muted && !manual;
    }

    static boolean distinctCaller(boolean reference, boolean allCaller, String words, String playback) {
        if (!reference || !allCaller) return false;
        String heard = normalize(words);
        String spoken = normalize(playback);
        if (heard.length() < 2 || spoken.isEmpty() ||
                spoken.contains(heard) || heard.contains(spoken)) return false;
        // A small transcription error should not turn loudspeaker echo into a new speaker.
        int overlap = 0;
        for (int i = 1; i < heard.length(); i++) {
            if (spoken.contains(heard.substring(i - 1, i + 1))) overlap++;
        }
        return overlap * 2 < heard.length() - 1;
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }
}
