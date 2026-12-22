package com.ai.assistance.operit.api.speech;

/** Per-utterance pause budget measured in 16 kHz, 512-sample VAD frames. */
public final class CallCadence {
    private int voiced;
    private int silence;
    private boolean hesitant;
    private volatile boolean started;
    public enum Intent { NONE, ACKNOWLEDGE, HOLD, STOP, FINISHED, OTHER }
    private volatile Intent intent = Intent.NONE;

    // A local hint, never a transcript of record or authorization to act.
    public static Intent classify(String draft) {
        if (draft == null || draft.isEmpty()) return Intent.NONE;
        String s = draft.trim().toLowerCase(java.util.Locale.ROOT);
        boolean question = s.endsWith("？") || s.endsWith("?");
        s = s.replaceAll("[\\s\\p{P}]+", "");
        if (s.isEmpty()) return Intent.NONE;
        if (s.matches("(诶|哎|你|请)?(停|停停|停停停|先停|停一下|先停一下|等下|等一下|等等|先等等|等会儿?|打住|先别说了?|别说了|听我说|让我说完|让我说|stop|wait)")) return Intent.STOP;
        if (s.matches("(嗯|恩|唔|哦|噢|啊|哈|嘿|对|是的|好|好的|我在听|你继续|嗯哼|没错|继续说){1,6}|m+h+m+|yeah|uhhuh|ok")) return Intent.ACKNOWLEDGE;
        if (s.matches(".*(我想说|我觉得|我在想|其实我|我想想|让我想想|那个|怎么说呢|就是说|因为|但是|然后|所以|比如说|还有就是|要不然|我的意思是|就是|呃+|um+|uh+|because|andthen)")) return Intent.HOLD;
        if (question || s.matches(".*(怎么样|可以吗|对不对|好吗|知道吗|你觉得呢|你怎么看|怎么办|你说呢|说完了|就这些|就这样吧|到你了|你听见了吗|完毕)")) return Intent.FINISHED;
        return Intent.OTHER;
    }

    public void setIntent(Intent value) { intent = value; }
    public void words(String draft) { intent = classify(draft); }


    public void reset() {
        voiced = silence = 0;
        hesitant = started = false;
        intent = Intent.NONE;
    }

    public void sample(boolean speech) {
        if (speech) {
            // Extend only on a pause followed by more speech, never on trailing silence alone.
            if (silence >= 480) hesitant = true;
            silence = 0;
            voiced = Math.min(8000, voiced + 32);
            started = true;
        } else if (voiced > 0) {
            silence = Math.min(4000, silence + 32);
        }
    }

    public boolean started() { return started; }

    public int pauseMillis() {
        if (intent == Intent.HOLD) return 3800;
        if (intent == Intent.FINISHED) return 900;
        if (intent == Intent.STOP) return 1100;
        if (hesitant || voiced >= 6000) return 3000;
        if (voiced > 0 && voiced <= 640) return 1500;
        return 2000;
    }
}
