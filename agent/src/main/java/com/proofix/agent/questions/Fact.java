package com.proofix.agent.questions;

import com.proofix.agent.evidence.Ledger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One measured fact about a page. {@code values}: what is sent to the AI and shown; empty: not measured, which is never the
 * same as 0. {@code here}: shown on the person's own computer only (a file and a line). {@code traced}: measured with
 * DevBuddy's tracing, which makes requests slower, so it never fits exactly to the page's time.
 */
public record Fact(String id, Kind kind, String what, Map<String, Object> values, String here, boolean traced) {

    public Fact(String id, Kind kind, String what, Map<String, Object> values, String here) {
        this(id, kind, what, values, here, false);
    }

    static final String TRACED = "measured with tracing";

    public enum Kind {
        TIME, SHARES, ERRORS, DB_CALLS, REPEATED, WAITING, CALCULATING, DB_TIME, OTHER_TIME, PROCESSES, SIZE, NAMES, LOGIN;

        boolean time() {
            return this == TIME || this == WAITING || this == CALCULATING || this == DB_TIME || this == OTHER_TIME;
        }
    }

    static final String PERCENT = "Percent";
    static final String NOT_MEASURED = "not measured";

    /** Fewer requests than this say little about a page's time. */
    static final int FEW = 5;

    public Fact {
        values = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    public boolean measured() {
        return !values.isEmpty();
    }

    /** As the AI gets it. */
    Map<String, Object> json() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("what", what);
        if (!measured()) m.put("notMeasured", true);
        m.putAll(values);
        if (measured() && traced) m.put("note", TRACED);
        return m;
    }

    /** The numbers an answer of the AI may repeat. A share or a ratio is only taken between two times of the page itself. */
    void into(Ledger ledger) {
        for (Map.Entry<String, Object> v : values.entrySet()) {
            if (!(v.getValue() instanceof Number n)) continue;
            if (v.getKey().endsWith(PERCENT)) {
                ledger.add(v.getKey().replace(PERCENT, "Share"), n.doubleValue() / 100);
                continue;
            }
            String key = v.getKey().equals("ms") ? kind.name().toLowerCase(java.util.Locale.ROOT) + "Ms" : v.getKey();
            ledger.add(key, n.doubleValue());
        }
    }

    private Object v(String key) {
        return values.get(key);
    }

    /** As a person reads it. */
    public String text() {
        return what + ": " + (measured() ? value() + (traced ? ", " + TRACED : "") : NOT_MEASURED);
    }

    private String value() {
        return switch (kind) {
            case TIME -> "usually " + v("ms") + " ms, the slowest 5% " + v("slowestMs") + " ms" + from();
            case SHARES -> String.join(", ", values.entrySet().stream().filter(e -> e.getKey().endsWith(PERCENT))
                    .map(e -> switch (e.getKey().replace(PERCENT, "")) {
                        case "waiting" -> "waiting for a connection";
                        default -> e.getKey().replace(PERCENT, "");
                    } + " " + e.getValue() + (e.getValue() instanceof Number ? "%" : "")).toList()) + from();
            case ERRORS -> v("failed") + " of " + v("requests") + " requests";
            case DB_CALLS, REPEATED -> String.valueOf(v("count")) + (values.containsKey("function") ? " in " + v("function") + (here == null ? "" : " (" + here + ")") : "");
            case WAITING, CALCULATING, DB_TIME, OTHER_TIME -> v("ms") + " ms" + from();
            case PROCESSES -> String.valueOf(v("processes"));
            case SIZE -> v("bytes") + " bytes";
            case NAMES -> v("names") instanceof List<?> l && !l.isEmpty() ? String.join(", ", l.stream().map(String::valueOf).toList()) : "none";
            case LOGIN -> Boolean.TRUE.equals(v("value")) ? "yes" : "no";
        };
    }

    /** The end of "We measured: ...", in simple words, written by code. */
    String said() {
        if (!measured()) return "nothing about this.";
        return plain() + (traced ? ", " + TRACED : "") + ".";
    }

    private String plain() {
        int at = what.lastIndexOf(" with ");
        String with = at >= 0 && what.substring(at).matches(" with \\d+ users?") ? what.substring(at) : "";
        return switch (kind) {
            case TIME -> "the page usually takes " + v("ms") + " ms" + with + ", and the slowest 5% take " + v("slowestMs") + " ms or more" + from();
            case SHARES -> "where the time of one request goes" + with + ": " + value();
            case ERRORS -> v("failed") + " of " + v("requests") + " requests failed" + with;
            case DB_CALLS -> "one request makes " + times("count", "database call");
            case REPEATED -> !values.containsKey("function") ? "no query is repeated again and again in one request"
                    : "one request runs the same query " + times("count", "time") + ", in " + v("function") + (here == null ? "" : " (" + here + ")");
            case WAITING -> "one request waits " + v("ms") + " ms for a free database connection" + with;
            case CALCULATING -> "one request calculates for " + v("ms") + " ms" + with + from();
            case DB_TIME -> "one request spends " + v("ms") + " ms in the database" + with + ", with the wait for its turn after each call";
            case OTHER_TIME -> "one request waits " + v("ms") + " ms for anything else" + with + ", such as its turn or another service";
            case PROCESSES -> times("processes", "process") + " of the app answered";
            case SIZE -> "the answer has " + v("bytes") + " bytes";
            case NAMES -> v("names") instanceof List<?> l && !l.isEmpty() ? "the address takes " + value() : "the address takes no values";
            case LOGIN -> "the page was opened " + (Boolean.TRUE.equals(v("value")) ? "with" : "without") + " a login";
        };
    }

    private String times(String key, String thing) {
        boolean one = v(key) instanceof Number n && n.doubleValue() == 1;
        return v(key) + " " + thing + (one ? "" : thing.endsWith("s") ? "es" : "s");
    }

    private String from() {
        if (!(v("requests") instanceof Number n)) return "";
        long k = n.longValue();
        return " (from " + k + (k == 1 ? " request" : " requests") + (k < FEW ? ", too few to rely on" : "") + ")";
    }
}
