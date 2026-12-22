package com.ai.assistance.operit.api.voice;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

public final class RealtimePcmChecks {
    static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static void rejects(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("invalid audio accepted");
    }

    public static void streamAndDrain() {
        RealtimePcmQueue pcm = new RealtimePcmQueue();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RealtimePcmQueue.Writer shortWrite = (data, start, size) -> {
            int accepted = Math.min(2, size);
            output.write(data, start, accepted);
            return accepted;
        };
        pcm.offer(new byte[] {1, 2, 3, 4, 5});
        check(pcm.pump(shortWrite, 8) == 2 && !pcm.receivedAll());
        check(pcm.pump((data, start, size) -> 0, 8) == 0 && pcm.hasData());
        pcm.offer(new byte[] {6, 7, 8});
        pcm.finish("completed");
        while (pcm.hasData()) pcm.pump(shortWrite, 8);
        check(Arrays.equals(output.toByteArray(), new byte[]{1, 2, 3, 4, 5, 6, 7, 8}));
        check(pcm.receivedAll() && !pcm.playedAll());
        check(pcm.observeHead(3) && !pcm.playedAll());
        pcm.pump(shortWrite, 8);
        check(pcm.writtenFrames() == 4 && pcm.observeHead(4) && pcm.playedAll());
        rejects(() -> pcm.offer(new byte[]{10, 11}));
    }

    public static void elapsedAndTerminalStatus() {
        RealtimePcmQueue pcm = new RealtimePcmQueue();
        pcm.offer(new byte[48000]);
        pcm.pump((data,start,size) -> size, 2400);
        check(pcm.observeHead(6000) && pcm.elapsedMillis() == 250 && !pcm.playedAll());
        check(!pcm.observeHead(5000) && pcm.elapsedMillis() == 250);
        check(pcm.observeHead(24001) && pcm.elapsedMillis() == 1000 && !pcm.playedAll());
        rejects(() -> pcm.finish("cancelled"));
        rejects(() -> pcm.finish("incomplete"));
        rejects(() -> pcm.finish("failed"));
        rejects(() -> pcm.finish(""));
        pcm.finish("completed");
        check(pcm.playedAll());
        RealtimePcmQueue broken = new RealtimePcmQueue();
        rejects(() -> broken.finish("completed"));
        broken.offer(new byte[] {1, 2, 3});
        rejects(() -> broken.finish("completed"));
        rejects(() -> broken.pump((data,start,size) -> -6, 8));
        rejects(() -> broken.pump((data,start,size) -> 1, 8));
        rejects(() -> broken.offer(new byte[RealtimePcmQueue.SAMPLE_RATE * 2 * 61]));
    }

    public static void unchangedScript() {
        RealtimeReadback words = new RealtimeReadback("今天 12 月，温度 3.5 度？");
        check(!words.verify());
        words.append("今天十");
        words.append("二月温度三点");
        words.append("五度");
        words.finishTranscript("今天十二月，温度三点五度。");
        check(words.verify());
        RealtimeReadback digits = new RealtimeReadback("号码 136 0012。");
        digits.finishTranscript("号码幺三六零零一二");
        check(digits.verify());
        RealtimeReadback version = new RealtimeReadback("GPT-6.3");
        version.finishTranscript("G P T 六点三");
        check(version.verify());
        RealtimeReadback question = new RealtimeReadback("你今天想吃什么？");
        rejects(() -> question.append("我想吃"));
        rejects(() -> question.finishTranscript("你今天想吃什么？我都可以。"));
        rejects(() -> new RealtimeReadback("余额是150").finishTranscript("余额是一百六十"));
        rejects(() -> new RealtimeReadback("不得转账").finishTranscript("转账"));
        RealtimeReadback cut = new RealtimeReadback("回家时记得拿伞");
        cut.append("回家时");
        rejects(cut::verify);
    }

    public static void main(String[] args) {
        streamAndDrain();
        elapsedAndTerminalStatus();
        unchangedScript();
        System.out.println("PASS realtime short writes, PCM split, drain, cancellation and readback");
    }
}
