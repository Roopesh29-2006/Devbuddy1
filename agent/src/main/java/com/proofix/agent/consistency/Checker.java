package com.proofix.agent.consistency;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Judges the end state of one run in which two actions overlapped, against the end states of doing them one after the other.
 * Only code decides, from numbers read from the database; no AI is asked.
 *
 * <p>A run is right only when one and the same order explains everything the rules see, taken together. One table as if A
 * came first and another as if B did is a state that no order gives.
 *
 * <p>A refused request is never called safe: a locked database or a request limit means the overlap did not happen, so the
 * run says nothing about what the app would do without it.
 */
public final class Checker {
    private Checker() {}

    /**
     * What a rule sees in the database. {@code broken}: how many times it is broken; {@code values}: what it watches, sorted,
     * without ids or times, so two runs that did the same have the same.
     */
    public record Reading(int broken, List<String> values) {
        public Reading {
            values = List.copyOf(values);
        }
    }

    /** How one of the two requests ended. */
    public enum Answer {
        /** As when the action is done alone. */
        DONE,
        /** Another answer without an error, such as "already used". */
        DECLINED,
        /** "database is locked", whatever status the app made of it. */
        LOCKED,
        /** PostgreSQL ended one of the two: a deadlock, a lock timeout or "could not serialize". */
        CONFLICT,
        /** 429, or 503 with Retry-After. */
        LIMITED,
        /** Another 5xx, or no answer. */
        ERROR;

        boolean refused() {
            return this == LOCKED || this == CONFLICT || this == LIMITED || this == ERROR;
        }
    }

    /** What one overlapped run counts as. */
    public enum Bucket {
        CONSISTENT("consistent"),
        INCONSISTENT("inconsistent"),
        /** Refused, but the state is one no order gives: not inconsistent by the overlap alone, and surely not safe. */
        HALF_DONE("refused, but left a half-done state"),
        LOCKED("the app refused the overlap: database is locked"),
        CONFLICT("the app refused the overlap: deadlock, lock timeout or \"could not serialize\""),
        LIMITED("the app refused the overlap: request limit"),
        ERROR("the app failed: server error or no answer");

        public final String words;

        Bucket(String words) {
            this.words = words;
        }
    }

    /**
     * The end states that are right, by rule name: {@code both}: A then B, and B then A; {@code onlyA}, {@code onlyB}: one of
     * them alone; {@code none}: before both.
     */
    public record Reference(List<Map<String, Reading>> both, Map<String, Reading> onlyA, Map<String, Reading> onlyB, Map<String, Reading> none) {
        public Reference {
            both = List.copyOf(both);
        }
    }

    /**
     * {@code rules}: the names of the rules this run fails, because no order of the two gives what they see. {@code broken}: those
     * of them that are broken in the data itself; the others only watch values that are impossible, such as a lost change.
     * {@code together}: when no rule fails by itself, those that no single order explains at once; else empty.
     */
    public record Judged(Bucket bucket, List<String> rules, List<String> broken, List<String> together) {
        /** One order explains everything the rules see. */
        boolean right() {
            return rules.isEmpty() && together.isEmpty();
        }
    }

    public static Judged judge(Reference right, Map<String, Reading> end, Answer a, Answer b) {
        List<Map<String, Reading>> allowed = new ArrayList<>(right.both());
        // what didn't happen may be missing from the state, but nothing else may
        if (b != Answer.DONE) allowed.add(right.onlyA());
        if (a != Answer.DONE) allowed.add(right.onlyB());
        if (a != Answer.DONE && b != Answer.DONE) allowed.add(right.none());
        List<String> rules = new ArrayList<>();
        List<String> broken = new ArrayList<>();
        for (Map.Entry<String, Reading> e : end.entrySet()) {
            Reading now = e.getValue();
            boolean known = false;
            int most = 0;
            for (Map<String, Reading> s : allowed) {
                Reading r = s.get(e.getKey());
                if (r == null) throw new IllegalArgumentException("no reference for a rule");
                known |= r.equals(now);
                most = Math.max(most, r.broken());
            }
            if (!known || now.broken() > most) rules.add(e.getKey());
            if (now.broken() > most) broken.add(e.getKey());
        }
        boolean refused = a.refused() || b.refused();
        List<String> together = rules.isEmpty() && !allowed.contains(end)
                ? end.keySet().stream().filter(name -> allowed.stream().anyMatch(s -> !s.get(name).equals(end.get(name)))).sorted().toList() : List.of();
        if (!rules.isEmpty() || !together.isEmpty()) return new Judged(refused ? Bucket.HALF_DONE : Bucket.INCONSISTENT, List.copyOf(rules), List.copyOf(broken), together);
        if (a == Answer.LOCKED || b == Answer.LOCKED) return new Judged(Bucket.LOCKED, List.of(), List.of(), List.of());
        if (a == Answer.CONFLICT || b == Answer.CONFLICT) return new Judged(Bucket.CONFLICT, List.of(), List.of(), List.of());
        if (a == Answer.LIMITED || b == Answer.LIMITED) return new Judged(Bucket.LIMITED, List.of(), List.of(), List.of());
        return new Judged(refused ? Bucket.ERROR : Bucket.CONSISTENT, List.of(), List.of(), List.of());
    }

    /** Rules that are broken without any overlap: an ordinary bug, not one of timing. */
    public static List<String> brokenAnyway(Reference right) {
        List<String> out = new ArrayList<>();
        for (Map<String, Reading> s : right.both()) {
            s.forEach((name, r) -> {
                if (r.broken() > right.none().get(name).broken() && !out.contains(name)) out.add(name);
            });
        }
        return out;
    }
}
