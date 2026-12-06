package com.proofix.runner.angio;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * [SEC] Every credential value DevBuddy holds during a run (from environment variables, and tokens or cookies a
 * login returned), so anything written or shown can have them removed. Values are only kept in memory.
 */
public final class Secrets {
    /** Shorter values are not registered: replacing them would mangle ordinary text (and they are not secret). */
    static final int MIN_LENGTH = 4;
    public static final String HIDDEN = "[hidden]";

    private final List<String> values = new CopyOnWriteArrayList<>();

    public void add(String value) {
        if (value != null && value.strip().length() >= MIN_LENGTH && !values.contains(value)) values.add(value);
    }

    /** {@code s} with every known secret replaced by {@value #HIDDEN} (longest first, so a part never survives). */
    public String redact(String s) {
        if (s == null || values.isEmpty()) return s;
        String out = s;
        List<String> sorted = values.stream().sorted((a, b) -> b.length() - a.length()).toList();
        for (String v : sorted) out = out.replace(v, HIDDEN);
        return out;
    }

    public boolean isEmpty() {
        return values.isEmpty();
    }

    @Override
    public String toString() {
        return "Secrets[" + values.size() + " held]";
    }
}
