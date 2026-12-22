package com.ai.assistance.operit.api.voice;

import java.util.concurrent.atomic.AtomicLong;

public final class CallPlaybackClockChecks {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void beforeNextWord() {
        String text = "你好，明天见";
        check(CallPlaybackClock.beforeRange(text, 0, 2).isEmpty());
        check(CallPlaybackClock.beforeRange(text, 3, 5).equals("你好，"));
        check(CallPlaybackClock.beforeRange(text, 5, 5).isEmpty());
        check(CallPlaybackClock.beforeRange(text, 3, 7).isEmpty());
        check(CallPlaybackClock.beforeRange("我😊好", 2, 4).isEmpty());
    }

    public static void stopAndPrefetch() {
        CallPlaybackClock clock = new CallPlaybackClock();
        AtomicLong position = new AtomicLong(0);
        Object first = new Object();
        Object second = new Object();
        clock.started(first, position::get);
        check(clock.elapsedMillis() == 0);
        position.set(800);
        check(clock.elapsedMillis() == 800);
        clock.clearIfIdle(); // next sentence prefetched while this one plays
        position.set(890);
        clock.ended(first, true);
        position.set(0); // media player was reset
        clock.ended(first, false); // late completion cannot erase the interruption
        check(clock.elapsedMillis() == 890);
        clock.clearIfIdle();
        check(clock.elapsedMillis() == 0);
        clock.started(second, position::get);
        clock.ended(first, true);
        position.set(11);
        check(clock.elapsedMillis() == 11);
        clock.ended(second, false);
        check(clock.elapsedMillis() == 0);
        clock.started(first, () -> -1L);
        check(clock.elapsedMillis() == 0);
        clock.started(second, () -> { throw new IllegalStateException("released"); });
        clock.ended(second, true);
        check(clock.elapsedMillis() == 0);
    }

    public static void main(String[] args) {
        beforeNextWord();
        stopAndPrefetch();
        System.out.println("PASS playback stop/prefetch, stale callback, unknown timing and prefix");
    }
}
