package com.ai.assistance.operit.ui.features.chat.voice;

import com.ai.assistance.operit.api.speech.CallCadence;
import java.util.regex.Pattern;

/** An optional listening cue is never a reply, a tool request or a decision to take the floor. */
final class CallAsidePolicy {
    private static final Pattern PHRASE = Pattern.compile(
        "(?:[一-鿿]{1,8}(?:[，,][一-鿿]{1,6})?|[A-Za-z]+(?: [A-Za-z]+){0,2})[。？！.?!]?");
    private static final Pattern SILENCE = Pattern.compile(
        "(?:静听|保持静听|沉默|保持沉默|继续听|不说话|不插话|无|listen|silent|silence|none|null|skip|pass)[。？！.?!]?",
        Pattern.CASE_INSENSITIVE);

    static boolean candidate(String partial) {
        CallCadence.Intent intent = CallCadence.classify(partial);
        return intent == CallCadence.Intent.OTHER || intent == CallCadence.Intent.HOLD;
    }

    // Require an explicit, complete one-line decision. Never salvage a prefix of malformed output.
    static String spoken(String output) {
        if (output == null || output.length() > 32) return null;
        String line = output.trim();
        if (!line.startsWith("SAY|")) return null;
        String words = line.substring(4);
        if (words.isEmpty() || words.length() > 16 || !PHRASE.matcher(words).matches() || SILENCE.matcher(words).matches()) return null;
        int letters = 0;
        for (int i = 0; i < words.length(); i++) {
            if (Character.isLetter(words.charAt(i))) letters++;
        }
        if (words.charAt(0) >= '一' && letters > 8) return null;
        return words;
    }
}
