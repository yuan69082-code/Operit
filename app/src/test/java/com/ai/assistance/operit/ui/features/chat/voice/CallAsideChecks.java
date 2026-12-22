package com.ai.assistance.operit.ui.features.chat.voice;

public final class CallAsideChecks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void letCallerSpeak() {
        for (String words : new String[]{null, "", "  ", "嗯哼", "先别说了", "等一下", "你觉得呢", "可以吗？", "wait"}) {
            check(!CallAsidePolicy.candidate(words));
        }
        check(CallAsidePolicy.candidate("我刚看到那只猫跑过来"));
        check(CallAsidePolicy.candidate("我其实一直在想怎么说呢"));
    }

    public static void onlyShortSpeech() {
        for (String words : new String[]{"嗯", "嗯，我在听。", "后来呢？", "原来是这样啊", "I see.", "Oh wow!"}) {
            check(words.equals(CallAsidePolicy.spoken(" SAY|" + words + "\n")));
        }
        for (String raw : new String[]{null, "", "LISTEN", "我在听", "SAY|", "SAY|静听", "SAY|LISTEN",
                "SAY|<think>嗯", "<think></think>SAY|嗯", "SAY|[笑]", "SAY|嗯\nSAY|好的", "SAY|嗯。好。",
                "SAY|嗯\u200B", "SAY|{tool}", "SAY|这一句，刚好有九个字", "SAY|嗯，听，你说", "SAY|I am right here",
                "SAY|嗯" + " ".repeat(30)}) {
            check(CallAsidePolicy.spoken(raw) == null);
        }
    }

    public static void main(String[] args) {
        letCallerSpeak();
        onlyShortSpeech();
        System.out.println("PASS aside turn eligibility, silence, speech and markup rejection");
    }
}
