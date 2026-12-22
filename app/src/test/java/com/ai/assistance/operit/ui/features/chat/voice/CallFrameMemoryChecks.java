package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.List;

public final class CallFrameMemoryChecks {
    private static void check(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    private static void add(CallFrameMemory memory, long at, int color) {
        byte[] data = {(byte)color};
        check(memory.probe(at) && memory.needsJpeg(at, data) && memory.add(at, data, data));
    }

    public static void sampleRate() {
        CallFrameMemory memory = new CallFrameMemory();
        add(memory, 0, 1);
        check(!memory.probe(499));
        check(memory.probe(500) && !memory.needsJpeg(500, new byte[]{2}));
        check(memory.probe(1500) && !memory.needsJpeg(1500, new byte[]{1}));
        add(memory, 2000, 1);
        check(memory.select(2000, 2000, 2000).size() == 1);
        add(memory, 2500, 80);
        check(!memory.probe(2600));
        add(memory, 3000, 120);
        check(memory.latest(3000)[0] == 120);
    }

    public static void speechTimeline() {
        CallFrameMemory memory = new CallFrameMemory();
        add(memory, 0, 5);
        add(memory, 2000, 5);
        add(memory, 3000, 90); // brief object, already gone by the time of the question
        add(memory, 4000, 5);
        add(memory, 6000, 5);
        add(memory, 7000, 50); // a different object appears while audio is analyzed
        List<CallFrameMemory.Frame> typed = memory.select(6000, 6000, 7000);
        check(typed.size() == 2 && typed.get(0).at == 3000 && typed.get(1).at == 6000);
        check(memory.select(0, 1000, 7000).size() == 1);
        check(memory.select(7000, 6000, 7000).isEmpty());
        check(memory.select(0, 7100, 7000).isEmpty());
        add(memory, 7500, 120);
        add(memory, 8000, 30);
        List<CallFrameMemory.Frame> speech = memory.select(7000, 8000, 8000);
        check(speech.size() == 3 && speech.get(0).at == 7000 && speech.get(1).at == 7500
                && speech.get(2).at == 8000);
        check(memory.select(15000, 15000, 15000).isEmpty());
    }

    public static void limitsAndLensChange() {
        CallFrameMemory memory = new CallFrameMemory();
        add(memory, 100, 12);
        check(memory.select(100, 100, 30100).size() == 1);
        check(memory.select(100, 100, 30101).isEmpty());
        byte[] large = new byte[2 * 1024 * 1024];
        check(memory.add(31000, large, new byte[]{65}));
        check(memory.add(32000, large, new byte[]{90}));
        check(memory.add(33000, large, new byte[]{22}));
        check(memory.select(31000, 31000, 33000).isEmpty());
        check(memory.select(32000, 33000, 33000).size() == 2);
        memory.close();
        check(memory.latest(33000) == null && memory.select(0, 33000, 33000).isEmpty());
        check(!memory.probe(34000) && !memory.add(34000, large, new byte[]{10}));
    }

    public static void main(String[] args) {
        sampleRate();
        speechTimeline();
        limitsAndLensChange();
        System.out.println("PASS frame cadence, delayed input, deduplication, time/byte bounds and lens close");
    }
}
