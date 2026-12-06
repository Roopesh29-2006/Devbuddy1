package com.proofix.agent.verdict;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Judges step-up levels against the {@link Target}, in our code. A level is given as the
 * {@code run_stepup} result shows it ({@code users, requests, p95Ms, errorShare, rateLimited}), so
 * the same rules work on a fresh result and on one read back from a saved chat.
 *
 * <p>A level meets the target when it answered requests, its p95 is under the target and its
 * error share is below the runner's breaking threshold ({@link StepUp#ERROR_SHARE}): errors count
 * against it, but "handles it" is never decided from errors alone. A level whose every request was
 * rate-limited is not measurable ({@code null}). {@link #upToUsers} counts up from the lowest level
 * and stops at the first level that does not meet the target.
 */
public final class Verdict {
    private Verdict() {}

    /** True, false, or null (not measurable: no answers, or every request rate-limited). */
    public static Boolean meets(Map<?, ?> level, int targetP95Ms) {
        long requests = num(level.get("requests")).longValue();
        long limited = num(level.get("rateLimited")).longValue();
        if (requests <= 0 || limited >= requests) return null;
        return num(level.get("p95Ms")).doubleValue() < targetP95Ms
                && num(level.get("errorShare")).doubleValue() < com.proofix.agent.Thresholds.MAX_ERROR_SHARE_FOR_TARGET;
    }

    /** The highest level of an unbroken run of levels meeting the target from the lowest; null when the first does not. */
    public static Integer upToUsers(List<? extends Map<?, ?>> levels, int targetP95Ms) {
        Integer up = null;
        for (Map<?, ?> l : levels) {
            if (!Boolean.TRUE.equals(meets(l, targetP95Ms))) break;
            up = num(l.get("users")).intValue();
        }
        return up;
    }

    /** The levels with {@code meetsTarget} added. */
    public static List<Map<String, Object>> annotate(List<? extends Map<?, ?>> levels, int targetP95Ms) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<?, ?> l : levels) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : l.entrySet()) m.put(String.valueOf(e.getKey()), e.getValue());
            m.put("meetsTarget", meets(l, targetP95Ms));
            out.add(m);
        }
        return out;
    }

    /**
     * The verdict line, e.g. "Meets the target (slowest 5% under 1000 ms) up to 50 users; not at
     * 100 (1137 ms)." The model never writes it.
     */
    public static String line(List<? extends Map<?, ?>> levels, int targetP95Ms) {
        String t = "the target (" + Target.describe(targetP95Ms) + ")";
        if (levels.isEmpty()) return "No verdict against " + t + ": no level was measured.";
        Map<?, ?> first = null;
        for (Map<?, ?> l : levels) {
            if (!Boolean.TRUE.equals(meets(l, targetP95Ms))) {
                first = l;
                break;
            }
        }
        if (first == null) {
            return "Meets " + t + " at every level tested, up to " + users(levels.get(levels.size() - 1)) + ".";
        }
        Integer up = upToUsers(levels, targetP95Ms);
        if (up != null) {
            return "Meets " + t + " up to " + users(up) + "; not at " + num(first.get("users")).intValue() + " ("
                    + why(first, targetP95Ms) + ").";
        }
        if (levels.stream().noneMatch(l -> Boolean.TRUE.equals(meets(l, targetP95Ms)))) {
            return "Does not meet " + t + " at any level tested; at " + users(first) + ": " + why(first, targetP95Ms) + ".";
        }
        return "Does not meet " + t + " at the lowest level tested: " + users(first) + " (" + why(first, targetP95Ms) + ").";
    }

    /** "No verdict against the target (...): no step-up test of POST /accounts ran in this chat." */
    public static String none(String page, int targetP95Ms) {
        return "No verdict against the target (" + Target.describe(targetP95Ms) + "): no step-up test of " + page
                + " ran in this chat.";
    }

    /** True when the verdict says the target was missed somewhere in what was tested. */
    public static boolean missed(List<? extends Map<?, ?>> levels, int targetP95Ms) {
        return levels.stream().anyMatch(l -> Boolean.FALSE.equals(meets(l, targetP95Ms)));
    }

    private static String why(Map<?, ?> l, int target) {
        if (meets(l, target) == null) return "not measurable: every request was rate-limited";
        String s = ms(num(l.get("p95Ms")).doubleValue());
        double errors = num(l.get("errorShare")).doubleValue();
        if (errors >= com.proofix.agent.Thresholds.MAX_ERROR_SHARE_FOR_TARGET) s += ", " + pct(errors) + " errors";
        return s;
    }

    private static String users(Map<?, ?> l) {
        return users(num(l.get("users")).intValue());
    }

    private static String users(int n) {
        return n + (n == 1 ? " user" : " users");
    }

    /** Whole milliseconds for people (one decimal under 1 ms). */
    static String ms(double v) {
        if (Math.abs(v) >= 1 || v == Math.rint(v)) return Math.round(v) + " ms";
        return String.format(Locale.ROOT, "%.1f", v) + " ms";
    }

    static String pct(double share) {
        double p = Math.round(share * 1000) / 10.0;
        return (p == Math.rint(p) ? Long.toString((long) p) : String.format(Locale.ROOT, "%.1f", p)) + "%";
    }

    private static Number num(Object o) {
        return o instanceof Number n ? n : 0;
    }
}
