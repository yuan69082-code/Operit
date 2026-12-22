package com.ai.assistance.operit.api.voice;

import java.util.function.LongSupplier;

/** Read only an active player's position. Prefetch and late callbacks must not move this clock. */
public final class CallPlaybackClock {
    private Object active;
    private LongSupplier readMillis;
    private long millis;

    synchronized void clearIfIdle() {
        if (active == null) millis = 0;
    }

    synchronized void started(Object player, LongSupplier reader) {
        active = player;
        readMillis = reader;
        millis = 0;
    }

    synchronized long elapsedMillis() {
        if (readMillis != null) {
            try {
                millis = Math.max(millis, readMillis.getAsLong());
            } catch (IllegalStateException ignored) {
                // A failed or already released player has no newer reliable position.
            }
        }
        return millis;
    }

    synchronized void ended(Object player, boolean interrupted) {
        if (player == null || active != player) return;
        if (interrupted) elapsedMillis();
        else millis = 0;
        active = null;
        readMillis = null;
    }

    // Android calls onRangeStart as the next range starts. Its end is still unheard.
    static String beforeRange(String text, int start, int end) {
        if (start <= 0 || end <= start || end > text.length() ||
                Character.isLowSurrogate(text.charAt(start))) return "";
        return text.substring(0, start);
    }
}
