package com.ai.assistance.operit.ui.features.chat.voice;

/** One optional decision per long utterance, with a call-wide cooldown even on error. */
final class CallAsideGate {
    private long current, started, attempted, next;

    void start(long turn, long now) {
        current = turn;
        started = now;
    }

    boolean claim(long turn, long now, String words, boolean allowed) {
        if (!allowed || turn <= 0 || turn != current || attempted == turn || now < next ||
                now - started < 8000 || words.length() < 14 || !CallAsidePolicy.candidate(words)) return false;
        attempted = turn;
        next = now + 30000;
        return true;
    }

    boolean accepts(long id, boolean allowed, String words) {
        return allowed && id > 0 && id == current && attempted == id && CallAsidePolicy.candidate(words);
    }

    void end() { current = 0; }
}
