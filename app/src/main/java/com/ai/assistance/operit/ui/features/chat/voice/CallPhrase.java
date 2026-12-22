package com.ai.assistance.operit.ui.features.chat.voice;

/** Dispatch a speakable clause without waiting for the entire answer. No mid-word splits. */
public final class CallPhrase {
    private CallPhrase() {}

    public static boolean complete(CharSequence text, boolean first) {
        int n = text.length();
        if (n == 0) return false;
        char ch = text.charAt(n-1);
        if ("。！？!?\n".indexOf(ch) >= 0) return true;
        if (n < (first ? 8 : 26) || "，,；; ".indexOf(ch) < 0) return false;
        if (ch == ' ' && n < 120) return false;
        if (ch == ',' && Character.isDigit(text.charAt(n-2))) return false;
        // Never expose half of an XML control flag or a quoted runtime marker to TTS.
        for (int i=n-2; i>=0; i--) {
            char c=text.charAt(i);
            if (c=='>' || c==']') break;
            if (c=='<' || c=='[') return false;
        }
        return true;
    }
}
