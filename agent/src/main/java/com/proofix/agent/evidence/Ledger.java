package com.proofix.agent.evidence;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The numbers this chat's measurements back: every number in its tool results (the {@code budget}
 * block aside, it is not a measurement, and any part marked {@code fromThisChat: false}, a run from
 * an earlier chat, which is history), each with the key it came under and a kind read from that
 * key (a share 0..1, milliseconds, seconds, or a plain count). Also the target, and the numbers the
 * person typed (accepted in replies only as bare counts, see {@link NumberCheck}). Rebuilt from the
 * saved chat on {@code --resume}.
 */
public final class Ledger {

    public enum Kind { SHARE, MS, SECONDS, COUNT }

    public record Value(String key, double value, Kind kind) {}

    private final List<Value> values = new ArrayList<>();
    private final Set<Double> typed = new HashSet<>();

    public synchronized Ledger copy() {
        Ledger l = new Ledger();
        l.values.addAll(values);
        l.typed.addAll(typed);
        return l;
    }

    /** A copy without the numbers the person typed (a report may cite measurements only). */
    public synchronized Ledger withoutTyped() {
        Ledger l = new Ledger();
        l.values.addAll(values);
        return l;
    }

    /** Every number in a tool result, recursively, except below {@code budget}. */
    public synchronized void addToolResult(Object result) {
        walk(null, result);
    }

    private void walk(String key, Object o) {
        if (o instanceof Map<?, ?> m) {
            if (Boolean.FALSE.equals(m.get("fromThisChat"))) return; // a run from an earlier chat: history, not evidence
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (k.equals("budget")) continue;
                walk(k, e.getValue());
            }
        } else if (o instanceof List<?> l) {
            for (Object x : l) walk(key, x);
        } else if (o instanceof Number n && key != null) {
            double v = n.doubleValue();
            if (Double.isFinite(v)) values.add(new Value(key, v, kind(key)));
        }
    }

    public synchronized void add(String key, double value) {
        values.add(new Value(key, value, kind(key)));
    }

    /** The numbers in something the person typed. */
    public synchronized void addTyped(String text) {
        for (NumberCheck.Written w : NumberCheck.extract(text)) typed.add(w.value());
    }

    public synchronized List<Value> values() {
        return List.copyOf(values);
    }

    public synchronized boolean typed(double v) {
        return typed.contains(v);
    }

    /** The kind of a value, from its key: ...Share/sampleRatio, ...Ms/...MsPer.../msPer..., ...seconds..., else a count. */
    static Kind kind(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        if (k.contains("share") || k.equals("sampleratio")) return Kind.SHARE;
        if (key.endsWith("Ms") || key.contains("MsPer") || k.startsWith("msper") || k.equals("ms")) return Kind.MS;
        if (k.contains("seconds")) return Kind.SECONDS;
        return Kind.COUNT;
    }
}
