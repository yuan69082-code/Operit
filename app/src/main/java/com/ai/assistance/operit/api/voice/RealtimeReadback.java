package com.ai.assistance.operit.api.voice;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Check the supplied audio transcript, not an independently generated text reply. */
final class RealtimeReadback {
    private static final Pattern NUMBERS = Pattern.compile("[0-9零〇一二三四五六七八九两幺十百千万]+");
    private static final String DIGITS = "零一二三四五六七八九";
    private final String script;
    private final StringBuilder partial = new StringBuilder();

    RealtimeReadback(String text) { script = normalize(text); }

    void append(String delta) {
        if (delta.isEmpty()) return;
        partial.append(delta);
        if (partial.length() > 65536) throw mismatch();
        // Delta boundaries can split a number ("十" + "二"), so check only stable prefixes.
        if (partial.length() > 256) return;
        String heard = normalize(partial.toString());
        int end = heard.length();
        while (end > 0 && Character.isDigit(heard.charAt(end - 1))) end--;
        if (end >= 2 && !script.startsWith(heard.substring(0, end))) throw mismatch();
    }

    void finishTranscript(String finalText) {
        if (finalText.trim().isEmpty()) return;
        if (!script.equals(normalize(finalText))) throw mismatch();
        partial.setLength(0);
        partial.append(finalText);
    }

    boolean verify() {
        if (partial.toString().trim().isEmpty()) return false;
        if (!script.equals(normalize(partial.toString()))) throw mismatch();
        return true;
    }

    private static IllegalStateException mismatch() {
        return new IllegalStateException("实时朗读与原文不符，已停止播放");
    }

    private static String normalize(String value) {
        String s = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replace('两', '二').replace('幺', '一').replace('〇', '零');
        Matcher m = NUMBERS.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) m.appendReplacement(out, digits(m.group()));
        m.appendTail(out);
        return out.toString().replaceAll("(?<![a-z0-9])[-−](?=[0-9])", "负")
                .replaceAll("(?<=[0-9])[.:](?=[0-9])", "点")
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static String digits(String value) {
        StringBuilder run = new StringBuilder();
        long sum = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            int digit = DIGITS.indexOf(ch);
            if (digit >= 0) run.append(digit);
            else if (ch >= '0' && ch <= '9') run.append(ch);
            else {
                if (run.length() > 8 || sum > 100000000L) return value;
                long count = run.length() == 0 ? 1 : Long.parseLong(run.toString());
                if (ch == '万') sum = (sum + (run.length() == 0 && sum > 0 ? 0 : count)) * 10000;
                else sum += count * (ch == '十' ? 10 : ch == '百' ? 100 : 1000);
                run.setLength(0);
            }
        }
        if (sum == 0) return run.toString();
        if (run.length() > 8) return value;
        return Long.toString(sum + (run.length() == 0 ? 0 : Long.parseLong(run.toString())));
    }
}
