package com.ai.assistance.operit.api.voice;

import java.util.ArrayDeque;

/** One 24 kHz PCM16 response. All access is serialized by its player's lock. */
final class RealtimePcmQueue {
    static final int SAMPLE_RATE = 24_000;
    private static final int MAX_BYTES = 60 * SAMPLE_RATE * 2;
    interface Writer { int write(byte[] data, int offset, int count); }

    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private int pending;
    private int offset;
    private long submitted;
    private long played;
    private boolean complete;
    private byte[] padding;
    private int padOffset;
    private int unpaired = -1;

    void offer(byte[] pcm) {
        if (complete) throw new IllegalStateException("语音已结束");
        if (pcm.length == 0) return;
        if (pcm.length > MAX_BYTES - pending || chunks.size() >= 2048) {
            throw new IllegalStateException("待播放语音积压过多");
        }
        // WebSocket events may split a PCM16 sample.
        if (unpaired >= 0) {
            byte[] combined = new byte[pcm.length + 1];
            combined[0] = (byte) unpaired;
            System.arraycopy(pcm, 0, combined, 1, pcm.length);
            pcm = combined;
            unpaired = -1;
        }
        if ((pcm.length & 1) != 0) {
            unpaired = pcm[pcm.length - 1] & 0xff;
            pcm = java.util.Arrays.copyOf(pcm, pcm.length - 1);
        }
        if (pcm.length > 0) {
            chunks.addLast(pcm);
            pending += pcm.length;
        }
    }

    void finish(String status) {
        if (!"completed".equals(status)) throw new IllegalStateException("实时语音响应未正常完成");
        if (unpaired >= 0) throw new IllegalStateException("实时语音缺少末尾采样");
        if (submitted == 0 && pending == 0) throw new IllegalStateException("实时语音没有返回音频");
        complete = true;
    }

    boolean hasData() { return pending > 0; }
    boolean receivedAll() { return complete; }
    boolean playedAll() { return complete && pending == 0 && played >= submitted; }
    boolean draining() { return played < submitted; }
    long elapsedMillis() { return played * 1000 / SAMPLE_RATE; }
    long writtenFrames() { return submitted; }

    boolean observeHead(long frames) {
        long before = played;
        played = Math.min(submitted, Math.max(played, frames));
        return played > before;
    }

    // A short write is normal. Keep its tail at the front, never credit silence as script audio.
    int pump(Writer sink, int bufferFrames) {
        if (hasData()) {
            byte[] first = chunks.getFirst();
            int n = write(sink, first, offset);
            offset += n;
            pending -= n;
            submitted += n / 2;
            if (offset == first.length) {
                chunks.removeFirst();
                offset = 0;
            }
            return n;
        }
        if (complete && draining()) {
            // Very short clips and a final packet after an underrun may not reach the
            // Android start threshold. Prime the tail, but end at the last real frame.
            if (padding == null) padding = new byte[bufferFrames * 2];
            if (padOffset < padding.length) padOffset += write(sink, padding, padOffset);
        }
        return 0;
    }

    private int write(Writer sink, byte[] data, int start) {
        int n = sink.write(data, start, data.length - start);
        if (n < 0 || n > data.length - start || (n & 1) != 0) {
            throw new IllegalStateException("实时语音写入失败 (" + n + ")");
        }
        return n;
    }
}
