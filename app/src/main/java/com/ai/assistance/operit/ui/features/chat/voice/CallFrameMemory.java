package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Bounded to one lens. Timestamps are on the same elapsed clock as call input. */
final class CallFrameMemory {
    private static final long RETENTION_MS = 30_000;
    private static final long LEAD_MS = 6_000;
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private long lastProbe = -500;
    private int bytes;
    private boolean closed;

    static final class Frame {
        final long at;
        final byte[] jpeg;
        final byte[] signature;
        Frame(long at, byte[] jpeg, byte[] signature) {
            this.at = at;
            this.jpeg = jpeg;
            this.signature = signature;
        }
    }

    // Compare small YUV samples twice a second, without decoding or hashing a whole image.
    synchronized boolean probe(long now) {
        if (closed || now - lastProbe < 500) return false;
        lastProbe = now;
        evict(now);
        return true;
    }

    synchronized boolean needsJpeg(long now, byte[] signature) {
        Frame last = frames.peekLast();
        return !closed && (last == null || now - last.at >= 2000 ||
                difference(last.signature, signature) > 0);
    }

    synchronized boolean add(long at, byte[] jpeg, byte[] signature) {
        if (closed || jpeg.length == 0 || jpeg.length > MAX_BYTES ||
                (!frames.isEmpty() && at - frames.getLast().at < 500)) return false;
        frames.addLast(new Frame(at, jpeg, signature));
        bytes += jpeg.length;
        evict(at);
        return true;
    }

    synchronized byte[] latest(long now) {
        evict(now);
        return frames.isEmpty() ? null : frames.getLast().jpeg;
    }

    synchronized void close() {
        closed = true;
        frames.clear();
        bytes = 0;
    }

    private void evict(long now) {
        while (!frames.isEmpty() && (now - frames.getFirst().at > RETENTION_MS || bytes > MAX_BYTES)) {
            bytes -= frames.removeFirst().jpeg.length;
        }
    }

    // Small sensor fluctuations and minor exposure shifts should not create a new panel.
    private static int difference(byte[] a, byte[] b) {
        int changed = 0;
        int total = 0;
        for (int i = 0; i < a.length; i++) {
            int delta = Math.abs((a[i] & 255) - (b[i] & 255));
            if (delta >= 20) changed++;
            total += delta;
        }
        return changed * 25 >= a.length || total >= a.length * 9 ? total : 0;
    }

    /** Pin the newest frame and the start, then retain a distinct transient change.
     * A later analysis callback cannot see images captured after this input. */
    synchronized List<Frame> select(long start, long end, long now) {
        evict(now);
        ArrayList<Frame> selected = new ArrayList<>(3);
        if (start < 0 || end < start || end > now) return selected;
        long from = start - LEAD_MS;
        Frame opening = null;
        Frame latest = null;
        for (Frame f : frames) {
            if (f.at < from || f.at > end) continue;
            if (f.at <= start) opening = f;
            latest = f;
        }
        if (latest == null) return selected;
        selected.add(latest);
        if (opening != null && difference(opening.signature, latest.signature) > 0) selected.add(opening);
        while (selected.size() < 3) {
            Frame best = null;
            int score = 0;
            for (Frame f : frames) {
                if (f.at < from || f.at > end) continue;
                int distance = Integer.MAX_VALUE;
                for (Frame prior : selected) {
                    distance = Math.min(distance, difference(f.signature, prior.signature));
                }
                if (distance > 0 && distance >= score) {
                    best = f;
                    score = distance;
                }
            }
            if (best == null) break;
            selected.add(best);
        }
        selected.sort(Comparator.comparingLong(f -> f.at));
        return selected;
    }
}
