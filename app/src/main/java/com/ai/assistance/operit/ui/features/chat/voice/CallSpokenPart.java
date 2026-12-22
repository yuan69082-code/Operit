package com.ai.assistance.operit.ui.features.chat.voice;

/** A playback head alone is not a word alignment. Only a reported text boundary can split a phrase. */
final class CallSpokenPart {
    private final String text;
    private int boundary;
    private long elapsed;

    CallSpokenPart(String text) { this.text = text; }

    void sample(long millis, String prefix) {
        elapsed = Math.max(elapsed, millis);
        if (prefix != null && prefix.length() < text.length() && text.startsWith(prefix) &&
                (prefix.isEmpty() || !Character.isHighSurrogate(prefix.charAt(prefix.length()-1)))) {
            boundary = Math.max(boundary, prefix.length());
        }
    }

    String spoken(boolean completed) { return completed ? text : text.substring(0, boundary); }
    String pending(boolean completed) { return completed ? "" : text.substring(boundary); }
    long millis() { return elapsed; }
}
