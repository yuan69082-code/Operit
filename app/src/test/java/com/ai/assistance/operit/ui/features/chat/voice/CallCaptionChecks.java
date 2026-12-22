package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.Arrays;

public final class CallCaptionChecks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void copyAndPreroll() {
        CallCaptionBuffer b = new CallCaptionBuffer();
        byte[] pre = {(byte) 0xff, 0x7f, 0, (byte) 0x80};
        short[] live = {4, -2, 5};
        check(!b.offerPcm16(0,1,pre));
        check(!b.offerPcm16(1,1,new byte[1]));
        check(!b.offer(1,1,live,4));
        check(b.offerPcm16(1,1,pre));
        check(b.offer(1,1,live,2));
        pre[0] = 0;
        live[0] = 0;
        var result = b.drain();
        check(result.segment.turn == 1 && result.segment.epoch == 1);
        check(Arrays.equals(result.pcm,new short[]{32767, -32768, 4, -2}));
        check(b.current(result.segment) && b.drain()==null);
        check(b.offer(1,1,live,1) && b.drain().segment == result.segment);
    }

    public static void latePreviewCannotCrossTurns() {
        CallCaptionBuffer b = new CallCaptionBuffer();
        short[] first = {3};
        short[] second = {6};
        check(b.offer(1,2,first,1));
        var old = b.drain();
        check(b.offer(1,2,first,1));
        check(b.offer(2,2,second,1));
        b.end(1);
        check(!b.current(old.segment) && !b.offer(1,2,first,1));
        var current = b.drain();
        check(b.current(current.segment) && Arrays.equals(current.pcm, second));
        check(b.offer(2,3,first,1));
        check(!b.current(current.segment) && !b.offer(2,2,second,1));
        var newer = b.drain();
        b.end(2);
        check(!b.current(newer.segment) && !b.offer(2,3,second,1));
        check(b.offer(3,4,second,1));
        b.close();
        check(b.drain()==null && !b.offer(4,5,first,1));
    }

    public static void boundedBacklog() {
        CallCaptionBuffer b = new CallCaptionBuffer();
        check(b.offer(1,1,new short[]{9},1));
        var active = b.drain().segment;
        check(b.offer(1,1,new short[16000],16000));
        check(b.offer(1,1,new short[]{12},1));
        var latest = b.drain();
        check(!b.current(active) && b.current(latest.segment));
        check(Arrays.equals(latest.pcm,new short[]{12}));
    }

    public static void main(String[] args) {
        copyAndPreroll();
        latePreviewCannotCrossTurns();
        boundedBacklog();
        System.out.println("PASS caption preroll, ownership, stale turn, mute and backlog");
    }
}
