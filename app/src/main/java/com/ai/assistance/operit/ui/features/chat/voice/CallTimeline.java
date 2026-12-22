package com.ai.assistance.operit.ui.features.chat.voice;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/** Call-owner thread only. Reserve speech before analysis so a later text cannot pass it. */
final class CallTimeline<T, V> {
    static final class Turn<T, V> {
        final long id;
        final List<T> parts = new ArrayList<>();
        V frame;
        boolean complete;

        Turn(long id, V frame) { this.id = id; this.frame = frame; }
    }

    private final ArrayDeque<Turn<T,V>> turns = new ArrayDeque<>();
    private final Consumer<T> discard;
    private final Consumer<V> release;
    private int texts;
    private int voices;

    CallTimeline(Consumer<T> discard, Consumer<V> release) {
        this.discard = discard;
        this.release = release;
    }

    int texts() { return texts; }
    boolean hasSpeech() { return voices > 0; }
    boolean isEmpty() { return turns.isEmpty(); }

    boolean text(T value, V frame) {
        if (texts >= 16) return false;
        Turn<T,V> entry = new Turn<>(0, frame);
        entry.parts.add(value);
        entry.complete = true;
        turns.addLast(entry);
        texts++;
        return true;
    }

    boolean begin(long id, V frame) {
        if (id <= 0 || voices >= 8) return false;
        turns.addLast(new Turn<>(id, frame));
        voices++;
        return true;
    }

    boolean speakingFirst(long id) {
        Turn<T,V> first = turns.peekFirst();
        return first != null && id > 0 && first.id == id && !first.complete && texts == 0;
    }

    V frame(long id) {
        if (id > 0) for (Turn<T,V> entry : turns) if (entry.id == id) return entry.frame;
        return null;
    }

    boolean full(long id) {
        for (Turn<T,V> turn : turns) if (turn.id == id) return turn.parts.size() >= 8;
        return false;
    }

    boolean append(long id, T value, boolean last) {
        for (Turn<T,V> entry : turns) {
            if (entry.id != id || entry.complete) continue;
            if (value != null) entry.parts.add(value);
            entry.complete = last;
            if (last && entry.parts.isEmpty()) cancel(id);
            return true;
        }
        return false;
    }

    Turn<T,V> poll() {
        Turn<T,V> entry = turns.peekFirst();
        if (entry == null || !entry.complete) return null;
        turns.removeFirst();
        if (entry.id == 0) texts--; else voices--;
        return entry;
    }

    void cancel(long id) {
        if (id <= 0) return;
        for (Iterator<Turn<T,V>> it = turns.iterator(); it.hasNext();) {
            Turn<T,V> entry = it.next();
            if (entry.id == id) {
                it.remove();
                voices--;
                dispose(entry);
                return;
            }
        }
    }

    void clearAudio(boolean incompleteOnly) {
        for (Iterator<Turn<T,V>> it = turns.iterator(); it.hasNext();) {
            Turn<T,V> entry = it.next();
            if (entry.id == 0 || (incompleteOnly && entry.complete)) continue;
            it.remove();
            voices--;
            dispose(entry);
        }
    }

    boolean holds(V frame) {
        for (Turn<T,V> entry : turns) if (entry.frame == frame) return true;
        return false;
    }

    void clearFrames() {
        for (Turn<T,V> entry : turns) {
            V old = entry.frame;
            entry.frame = null;
            if (old != null) release.accept(old);
        }
    }

    void clear() {
        while (!turns.isEmpty()) dispose(turns.removeFirst());
        texts = voices = 0;
    }

    private void dispose(Turn<T,V> entry) {
        entry.parts.forEach(discard);
        if (entry.frame != null) release.accept(entry.frame);
    }
}
