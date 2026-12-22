package com.ai.assistance.operit.ui.features.chat.voice;

import com.ai.assistance.operit.api.speech.CallCadence;
import java.util.ArrayList;
import java.util.List;

public final class CallTimelineChecks {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    public static void orderAndFrames() {
        List<String> discarded = new ArrayList<>();
        List<String> released = new ArrayList<>();
        CallTimeline<String,String> q = new CallTimeline<>(discarded::add, released::add);
        check(q.begin(1,"cat"));
        check(q.text("B","table"));
        check(q.begin(2,"window"));
        check(q.append(2,"C",true));
        check(q.append(1,"A1",false));
        check(q.poll() == null);
        check(q.append(1,"A2",true));
        var a = q.poll();
        check(a.parts.equals(List.of("A1","A2")) && "cat".equals(a.frame));
        var b = q.poll();
        check(b.parts.equals(List.of("B")) && "table".equals(b.frame));
        q.clearFrames();
        check(released.equals(List.of("window")) && q.poll().frame == null);
        check(q.isEmpty() && !q.append(1,"late",true));
        check(q.begin(3,null) && q.append(3,"half",false) && q.text("D",null));
        q.clearAudio(true);
        check(discarded.equals(List.of("half")) && q.poll().parts.equals(List.of("D")));
        check(q.begin(4,null) && q.append(4,null,true) && q.isEmpty());
    }

    public static void interruption() {
        CallInterruption gate = new CallInterruption();
        for (int i=0; i<120; i++) check(!gate.sample(7, i%8 == 0));
        gate.reset();
        for (int i=0; i<15; i++) check(!gate.sample(7,true));
        check(gate.sample(7,true) && !gate.sample(7,true));
        check(CallInterruption.current(gate.candidate(),7,false,false));
        check(!CallInterruption.current(gate.candidate(),8,false,false));
        check(!CallInterruption.current(7,7,true,false) && !CallInterruption.current(7,7,false,true));
        check(!CallInterruption.distinctCaller(true,true,"等一下！","我说，等一下。"));
        check(!CallInterruption.distinctCaller(true,true,"我在这里陪你呢","我在这里陪你啊"));
        check(!CallInterruption.distinctCaller(false,true,"好呀","早安"));
        check(!CallInterruption.distinctCaller(true,false,"好呀","早安"));
        check(CallInterruption.distinctCaller(true,true,"好呀","早安"));
        gate.reset();
        check(gate.candidate()==0 && !gate.sample(0,true));
    }

    public static void buffer() {
        CallAudioBuffer<Integer> b = new CallAudioBuffer<>();
        for (int i = 1; i <= 8; i++) check(b.offer(i,true) == null);
        check(b.offer(9,true) == 9);
        check(b.offer(20,false) == null);
        for (int i = 21; i <= 70; i++) check(b.offer(i,false) == i-1);
        for (int i = 1; i <= 8; i++) check(b.poll() == i);
        check(b.poll() == 70 && b.poll() == null);
        check(b.offer(77,false) == null && b.offer(78,true) == 77);
        check(b.poll()==78 && b.poll()==null);
        CallTimeline<String,String> t = new CallTimeline<>(s->{},s->{});
        check(t.begin(1,null));
        for (int i=0;i<8;i++) check(!t.full(1) && t.append(1,"a",false));
        check(t.full(1));
        t.cancel(1);
        check(!t.append(1,"late",true) && t.isEmpty());
    }

    public static void cadence() {
        CallCadence c = new CallCadence();
        for (int i = 0; i < 600; i++) c.sample(false);
        check(!c.started() && c.pauseMillis()==2000);
        for (int i = 0; i < 16; i++) c.sample(true);
        check(c.started() && c.pauseMillis()==1500);
        for (int i = 0; i < 35; i++) c.sample(false);
        check(c.pauseMillis()==1500);
        c.sample(true);
        check(c.pauseMillis()==3000);
        c.reset();
        for (int i=0;i<80;i++) c.sample(true);
        check(c.pauseMillis()==2000);
        for (int i=0;i<140;i++) c.sample(true);
        check(c.pauseMillis()==3000);
    }

    public static void state() {
        check(!CallInputState.pending(false,false,false,false));
        check(CallInputState.pending(false,false,false,true));
        check(CallInputState.pending(false,true,false,false));
        check(CallInputState.pending(false,false,true,false));
        check(CallInputState.pending(true,false,false,false));
        check(CallInputState.continuous(true,false,false));
        check(!CallInputState.continuous(true,true,false));
        check(!CallInputState.continuous(true,false,true));
        check(!CallInputState.continuous(false,false,false));
        check(CallInputState.elapsed(32000,false)==1000 && CallInputState.elapsed(32000,true)==0);
        check(CallInputState.elapsed(0,false)==0 && CallInputState.elapsed(3200,false)==100);
    }

    public static void callCycle() {
        for (int round=0; round<100; round++) {
            boolean video = (round & 1) == 0;
            List<String> deleted = new ArrayList<>();
            CallTimeline<String,String> q = new CallTimeline<>(deleted::add, deleted::add);
            CallAudioBuffer<String> audio = new CallAudioBuffer<>();
            CallCadence c = new CallCadence();
            CallInterruption gate = new CallInterruption();
            String frame = video ? "A" : null;
            check(q.begin(1,frame));
            for (int i=0;i<16;i++) {
                c.sample(true);
                check(gate.sample(10,true) == (i == 15));
            }
            check(CallInterruption.current(gate.candidate(),10,false,false));
            check(!CallInterruption.current(gate.candidate(),11,false,false));
            for (int i=0;i<21;i++) c.sample(false);
            c.sample(true);
            check(c.pauseMillis()==3000);
            check(q.text("typed",video ? "B" : null));
            check(CallInputState.pending(false,c.started(), !q.isEmpty(),false));
            check(audio.offer("a",true)==null && audio.offer("air",false)==null);
            check("air".equals(audio.offer("b",true)));
            check(q.append(1,audio.poll(),false) && q.poll()==null);
            check(q.append(1,audio.poll(),true));
            var first = q.poll();
            check(first.frame==frame && first.parts.equals(List.of("a","b")));
            q.clearFrames();
            check(q.begin(2,null) && q.append(2,"partial",false));
            q.clearAudio(false);
            check(!CallInputState.continuous(true,false,true));
            check(!q.append(2,"stale",true) && deleted.contains("partial"));
            var typed = q.poll();
            check(typed != null && typed.parts.equals(List.of("typed")) && typed.frame==null);
            c.reset();
            gate.reset();
            check(q.begin(3,null) && q.append(3,"new",true));
            check(q.poll().parts.equals(List.of("new")));
            q.clear();
            check(q.isEmpty() && audio.poll()==null && !c.started() && gate.candidate()==0);
        }
    }

    public static void main(String[] args) {
        orderAndFrames();
        interruption();
        System.out.println("PASS interruption");
        buffer();
        System.out.println("PASS buffer");
        cadence();
        System.out.println("PASS cadence");
        state();
        System.out.println("PASS state");
        callCycle();
        System.out.println("PASS callCycle");
        System.out.println("PASS order and frame isolation");
    }
}
