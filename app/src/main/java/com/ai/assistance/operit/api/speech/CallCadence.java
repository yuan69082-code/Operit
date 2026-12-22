package com.ai.assistance.operit.api.speech;

/** Per-utterance pause budget measured in 16 kHz, 512-sample VAD frames. */
public final class CallCadence {
    private int voiced;
    private int silence;
    private boolean hesitant;
    private volatile boolean started;

    public void reset() {
        voiced = silence = 0;
        hesitant = started = false;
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
        if (hesitant || voiced >= 6000) return 3000;
        if (voiced > 0 && voiced <= 640) return 1500;
        return 2000;
    }
}
