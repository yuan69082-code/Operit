package com.ai.assistance.operit.ui.features.chat.voice;

import com.ai.assistance.operit.api.speech.CallCadence;

public final class CallLiveChecks {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void naturalPhrases() {
        check(CallPhrase.complete("我刚才也注意到了，",true));
        check(!CallPhrase.complete("我刚才也注意到了，",false));
        check(!CallPhrase.complete("一共花了大约102,",true));
        check(!CallPhrase.complete("不要把<voice_call_wait seconds=3,",true));
        check(!CallPhrase.complete("我觉得，",true));
        check(CallPhrase.complete("好。",false));
    }

    public static void interruptAndWait() {
        CallCadence c = new CallCadence();
        c.sample(true);
        c.words("我觉得……"); check(c.pauseMillis()==3800);
        c.words("你怎么看？"); check(c.pauseMillis()==900);
        c.reset(); c.sample(true); check(c.pauseMillis()==1500);
        CallInterruption i = new CallInterruption();
        for(int n=0; n<17; n++) i.sample(7,true);
        check(!i.takeFloor(7, CallCadence.classify("嗯，嗯")));
        check(!i.takeFloor(7, CallCadence.Intent.NONE));
        check(i.takeFloor(7, CallCadence.classify("等一下")));
        check(!i.takeFloor(8, CallCadence.classify("等一下")));
        check(!CallInterruption.distinctCaller(true,true,"你继续","刚才那件事"));
        check(CallCadence.classify("嗯，可我不同意") == CallCadence.Intent.OTHER);
        check(CallCadence.classify("我没说让你停") != CallCadence.Intent.STOP);
        for(int n=0;n<20;n++) i.sample(7,true);
        check(i.takeFloor(7,CallCadence.Intent.NONE));
    }

    public static void frameIsolation() {
        java.util.List<String> released = new java.util.ArrayList<>();
        CallTimeline<String,String> turns = new CallTimeline<>(s->{}, released::add);
        check(turns.begin(1,"前镜头") && turns.text("文字","当时的画面"));
        check(turns.begin(2,"后镜头"));
        check("前镜头".equals(turns.frame(1)) && "后镜头".equals(turns.frame(2)));
        check(turns.frame(0)==null && turns.frame(3)==null);
        turns.clearFrames();
        check(turns.frame(1)==null && turns.frame(2)==null && released.size()==3);
        turns.append(1,"语音",true);
        check(turns.poll().frame==null && turns.poll().frame==null);
    }

    public static void spokenProgress() {
        CallSpokenPart p = new CallSpokenPart("听到这里就打断");
        p.sample(9999, "其他"); check(p.spoken(false).isEmpty());
        p.sample(2, "听到这里"); p.sample(0, "听到");
        check(p.spoken(false).equals("听到这里"));
        check(p.pending(false).equals("就打断"));
        check(p.pending(true).isEmpty() && p.spoken(true).equals("听到这里就打断"));
        check(p.millis()==9999);
        CallSpokenPart q = new CallSpokenPart("还没确认");
        q.sample(90,"还没确认"); check(q.spoken(false).isEmpty());
    }

    public static void optionalCues() {
        CallAsideGate gate = new CallAsideGate();
        String speech = "今天在医院回家的路上遇见一只小猫";
        gate.start(1,0);
        check(!gate.claim(1,7900,speech,true));
        check(!gate.claim(1,8000,speech,false));
        check(gate.claim(1,8000,speech,true));
        check(gate.accepts(1,true,speech));
        check(!gate.accepts(1,true,"等一下"));
        check(!gate.accepts(1,false,speech));
        check(!gate.claim(1,40000,speech,true));
        gate.end(); check(!gate.accepts(1,true,speech));
        gate.start(2,15000);
        check(!gate.claim(2,37000,speech,true));
        check(gate.claim(2,38000,speech,true));
        CallTimeline<String,String> timeline = new CallTimeline<>(a->{},b->{});
        timeline.begin(2,null); check(timeline.speakingFirst(2));
        timeline.text("等一下",null); check(!timeline.speakingFirst(2));
    }

    public static void liveCallCycle() {
        for (int round=0; round<100; round++) {
            final boolean video = (round & 1) == 0, optIn = round % 3 != 0;
            final String words = "我今天下班的时候看到了门口那只猫然后";
            CallTimeline<String,Long> timeline = new CallTimeline<>(a->{},b->{});
            CallCaptionBuffer captions = new CallCaptionBuffer();
            CallAsideGate cues = new CallAsideGate();
            CallFrameMemory memory = new CallFrameMemory();
            CallCadence cadence = new CallCadence();
            CallInterruption barge = new CallInterruption();
            check(timeline.begin(1,video ? 1000L : null));
            cues.start(1,1000);
            if (video) {
                check(memory.add(1100,new byte[]{1},new byte[]{1}));
                check(memory.add(9500,new byte[]{2},new byte[]{90}));
            }
            check(captions.offer(1,round,new short[]{1,2},2));
            var sample = captions.drain();
            cadence.sample(true); cadence.words(words);
            check(cadence.pauseMillis() == 3800 && captions.current(sample.segment));
            check(cues.claim(1,9100,words,optIn && timeline.speakingFirst(1)) == optIn);
            check(timeline.text("刚才那个",null) && timeline.poll()==null);
            check(!cues.accepts(1,timeline.speakingFirst(1),words));
            cues.end(); captions.end(1); cadence.reset();
            check(!captions.current(sample.segment) && !cues.accepts(1,true,words));
            check(timeline.append(1,words,true));
            var voice = timeline.poll();
            if (video) {
                check(memory.add(12000,new byte[]{3},new byte[]{120}));
                var shots = memory.select(voice.frame,10000,13000);
                check(shots.size()==2 && shots.get(1).at==9500);
            } else check(voice.frame==null);
            check(timeline.poll().parts.get(0).equals("刚才那个"));
            CallSpokenPart reply = new CallSpokenPart("我记得，是它。");
            for (int i=0;i<19;i++) barge.sample(2,true);
            check(!barge.takeFloor(2,CallCadence.classify("嗯嗯")));
            check(barge.takeFloor(2,CallCadence.classify("先停")));
            reply.sample(500,"我记得");
            check(reply.spoken(false).equals("我记得") && reply.pending(false).equals("，是它。"));
            memory.close(); timeline.clear(); captions.close(); barge.reset();
            check(memory.latest(14000)==null && timeline.isEmpty() && !captions.offer(2,round,new short[]{1},1));
        }
    }

    public static void main(String[] args) {
        naturalPhrases();
        interruptAndWait();
        frameIsolation();
        spokenProgress();
        optionalCues();
        liveCallCycle();
        System.out.println("PASS live conversation checks");
    }
}
