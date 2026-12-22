package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.Arrays;

/** AudioRecord reuses its read buffer. Keep up to one second of copied 16 kHz PCM.
 * This preview buffer never owns a recording submitted to the main model. */
final class CallCaptionBuffer {
    static final class Segment {
        final long turn;
        final int epoch;
        Segment(long turn, int epoch) { this.turn = turn; this.epoch = epoch; }
    }

    static final class Batch {
        final Segment segment;
        final short[] pcm;
        Batch(Segment segment, short[] pcm) { this.segment = segment; this.pcm = pcm; }
    }

    private final short[] samples = new short[16_000];
    private int size;
    private Segment active;
    private long ended;
    private boolean closed;

    private boolean reserve(long id, int epoch, int count) {
        if (closed || id <= ended || count <= 0 || count > samples.length) return false;
        if (active != null && (id < active.turn || epoch < active.epoch)) return false;
        // Never splice discontinuous audio together, even when decoding falls behind.
        if (active == null || id != active.turn || epoch != active.epoch || size + count > samples.length) {
            clearAudio();
            active = new Segment(id, epoch);
        }
        return true;
    }

    synchronized boolean offer(long id, int epoch, short[] pcm, int count) {
        if (count > pcm.length || !reserve(id, epoch, count)) return false;
        System.arraycopy(pcm, 0, samples, size, count);
        size += count;
        return true;
    }

    synchronized boolean offerPcm16(long id, int epoch, byte[] bytes) {
        if ((bytes.length & 1) != 0 || !reserve(id, epoch, bytes.length / 2)) return false;
        for (int i = 0; i < bytes.length; i += 2) {
            samples[size++] = (short) ((bytes[i] & 255) | (bytes[i+1] << 8));
        }
        return true;
    }

    synchronized Batch drain() {
        if (size == 0) return null;
        Batch batch = new Batch(active, Arrays.copyOf(samples, size));
        clearAudio();
        return batch;
    }

    synchronized boolean current(Segment segment) {
        return active != null && active == segment;
    }

    synchronized void end(long id) {
        ended = Math.max(ended, id);
        if (active != null && active.turn <= ended) {
            active = null;
            clearAudio();
        }
    }

    synchronized void close() {
        closed = true;
        active = null;
        clearAudio();
    }

    private void clearAudio() {
        Arrays.fill(samples, 0, size, (short) 0);
        size = 0;
    }
}
