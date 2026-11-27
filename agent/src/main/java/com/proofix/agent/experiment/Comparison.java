package com.proofix.agent.experiment;

import com.proofix.agent.Thresholds;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Baseline versus experiment, in our code: per level both runs reached, the time per request split
 * into the wait for a database connection, database time and everything else, and one
 * classification at the highest level both reached:
 * <ul>
 *   <li>{@link Kind#INCONCLUSIVE} when either run has no traced data at that level, or an error
 *       share of {@value Thresholds#EXPERIMENT_MAX_ERROR_SHARE} or more;</li>
 *   <li>{@link Kind#NO_EFFECT} (the setting is not the bottleneck) when the wait was under
 *       {@value Thresholds#EXPERIMENT_MIN_WAIT_SHARE} of the time already, or fell by less than
 *       {@value Thresholds#EXPERIMENT_WAIT_DROP};</li>
 *   <li>{@link Kind#QUEUE_MOVED} (the work per request is the cause) when the wait fell by at least
 *       {@value Thresholds#EXPERIMENT_WAIT_DROP} and database time per request rose by at least
 *       {@value Thresholds#EXPERIMENT_DB_RISE};</li>
 *   <li>{@link Kind#CAPACITY} (more capacity helps) when the wait fell by at least
 *       {@value Thresholds#EXPERIMENT_WAIT_DROP}, the average time by at least
 *       {@value Thresholds#EXPERIMENT_TOTAL_DROP}, and database time rose by less than
 *       {@value Thresholds#EXPERIMENT_DB_RISE};</li>
 *   <li>{@link Kind#INCONCLUSIVE} otherwise.</li>
 * </ul>
 * Shares are relative to the baseline; "at least" includes the threshold. The summary line is ours,
 * with the runs' numbers rounded for people; no name or number in it comes from anywhere else.
 */
public final class Comparison {
    private Comparison() {}

    public enum Kind { CAPACITY, QUEUE_MOVED, NO_EFFECT, INCONCLUSIVE }

    /**
     * One run at one level: average ms per request; the wait for a connection (ms per request and share
     * of the time); database time (ms per request, all databases); the error share; whether it was traced.
     */
    public record Metrics(int users, String runId, double avgMs, double waitMs, double waitShare, double dbMs, double errorShare,
                          boolean traced, String poolNode) {
        public Metrics(int users, String runId, double avgMs, double waitMs, double waitShare, double dbMs, double errorShare,
                       boolean traced) {
            this(users, runId, avgMs, waitMs, waitShare, dbMs, errorShare, traced, null);
        }

        public double otherMs() {
            return Math.max(0, avgMs - waitMs - dbMs);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runId", runId);
            m.put("avgMs", round1(avgMs));
            m.put("poolWaitMsPerRequest", round1(waitMs));
            m.put("poolWaitShare", Math.round(waitShare * 1000) / 1000.0);
            m.put("databaseMsPerRequest", round1(dbMs));
            m.put("otherMsPerRequest", round1(otherMs()));
            m.put("errorShare", errorShare);
            m.put("traced", traced);
            return m;
        }

        /** From a run's hotspots answer ({@code RunQueries.hotspots}); {@code answer} null: not traced. */
        public static Metrics of(int users, String runId, double errorShare, double levelAvgMs, Map<String, Object> answer) {
            if (answer == null || !(answer.get("run") instanceof Map<?, ?> run) || num(run.get("tracedRequests")) <= 0) {
                return new Metrics(users, runId, levelAvgMs, 0, 0, 0, errorShare, false);
            }
            double wait = 0;
            double share = 0;
            double db = 0;
            String pool = null;
            for (Object o : (List<?>) answer.get("hotspots")) {
                Map<?, ?> h = (Map<?, ?>) o;
                String label = String.valueOf(h.get("label"));
                if (label.equals("Datastore")) db += num(h.get("selfMsPerRequest"));
                else if (!label.equals("Method")) { // the connection pool: its own time is the wait for a connection
                    wait += num(h.get("selfMsPerRequest"));
                    share += num(h.get("selfShare"));
                    if (pool == null && h.get("key") instanceof String k) pool = k;
                }
            }
            double avg = run.get("avgMs") instanceof Number n ? n.doubleValue() : levelAvgMs;
            return new Metrics(users, runId, avg, wait, share, db, errorShare, true, pool);
        }
    }

    /** The classification at one level, and why (for INCONCLUSIVE). */
    public record Verdict(Kind kind, String reason) {}

    /** The rules (see the class comment) for {@code b} (baseline) and {@code e} (experiment) at one level. */
    public static Verdict classify(Metrics b, Metrics e) {
        if (!b.traced() || !e.traced()) {
            return new Verdict(Kind.INCONCLUSIVE, "no traced data at " + users(b.users()) + " in the "
                    + (!b.traced() ? "baseline" : "experiment"));
        }
        for (Metrics m : List.of(b, e)) {
            if (m.errorShare() >= Thresholds.EXPERIMENT_MAX_ERROR_SHARE) {
                return new Verdict(Kind.INCONCLUSIVE, "errors at " + users(m.users()) + " in the " + (m == b ? "baseline" : "experiment")
                        + " (" + pct(m.errorShare()) + ")");
            }
        }
        if (b.waitShare() < Thresholds.EXPERIMENT_MIN_WAIT_SHARE) return new Verdict(Kind.NO_EFFECT, null);
        if (drop(b.waitMs(), e.waitMs()) < Thresholds.EXPERIMENT_WAIT_DROP) return new Verdict(Kind.NO_EFFECT, null);
        if (rise(b.dbMs(), e.dbMs()) >= Thresholds.EXPERIMENT_DB_RISE) return new Verdict(Kind.QUEUE_MOVED, null);
        if (drop(b.avgMs(), e.avgMs()) >= Thresholds.EXPERIMENT_TOTAL_DROP) return new Verdict(Kind.CAPACITY, null);
        return new Verdict(Kind.INCONCLUSIVE, "the wait fell but the average time did not drop by "
                + pct(Thresholds.EXPERIMENT_TOTAL_DROP));
    }

    /** Relative drop from {@code before} to {@code after} (0 when there was nothing to drop). */
    static double drop(double before, double after) {
        return before > 0 ? (before - after) / before : 0;
    }

    /** Relative rise from {@code before} to {@code after} (any rise from 0 counts as a full rise). */
    static double rise(double before, double after) {
        if (before > 0) return (after - before) / before;
        return after > 0 ? Double.POSITIVE_INFINITY : 0;
    }

    /** The whole comparison. */
    public record Result(List<Metrics[]> levels, Integer comparedAtUsers, Verdict verdict, String summary) {

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            List<Object> per = new ArrayList<>();
            for (Metrics[] pair : levels) {
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("users", pair[0].users());
                l.put("baseline", pair[0].toJson());
                l.put("experiment", pair[1].toJson());
                per.add(l);
            }
            m.put("perLevel", per);
            m.put("comparedAtUsers", comparedAtUsers);
            if (!levels.isEmpty()) {
                Metrics[] top = levels.get(levels.size() - 1);
                String pool = top[0].poolNode() != null ? top[0].poolNode() : top[1].poolNode();
                if (pool != null) m.put("poolNode", pool);
            }
            m.put("classification", verdict.kind().name());
            if (verdict.reason() != null) m.put("inconclusiveBecause", verdict.reason());
            m.put("summary", summary);
            return m;
        }
    }

    /**
     * Compares the levels of two step-ups ({@code run_stepup} result levels: users, runId, avgMs,
     * errorShare) of the same page, reading each run's hotspots through {@code hotspots} (null: not on the map).
     */
    public static Result compare(List<? extends Map<?, ?>> baseline, List<? extends Map<?, ?>> experiment,
                                 Function<String, Map<String, Object>> hotspots, String setting, int value) {
        List<Metrics[]> pairs = new ArrayList<>();
        for (Map<?, ?> b : baseline) {
            int u = (int) num(b.get("users"));
            for (Map<?, ?> e : experiment) {
                if ((int) num(e.get("users")) != u) continue;
                pairs.add(new Metrics[] {metrics(b, hotspots), metrics(e, hotspots)});
            }
        }
        if (pairs.isEmpty()) {
            Verdict v = new Verdict(Kind.INCONCLUSIVE, "the two tests reached no common level");
            return new Result(pairs, null, v, "Inconclusive: " + v.reason() + ".");
        }
        Metrics[] top = pairs.get(pairs.size() - 1);
        Verdict v = classify(top[0], top[1]);
        return new Result(pairs, top[0].users(), v, summary(v, top[0], top[1], setting, value));
    }

    private static Metrics metrics(Map<?, ?> level, Function<String, Map<String, Object>> hotspots) {
        String id = level.get("runId") instanceof String s ? s : null;
        return Metrics.of((int) num(level.get("users")), id, num(level.get("errorShare")), num(level.get("avgMs")),
                id == null ? null : hotspots.apply(id));
    }

    /** The code-written summary line. */
    static String summary(Verdict v, Metrics b, Metrics e, String setting, int value) {
        String with = "with " + setting + " " + value;
        return switch (v.kind()) {
            case QUEUE_MOVED -> "Queue moved: " + with + " the wait fell from " + ms(b.waitMs()) + " to " + ms(e.waitMs())
                    + " per request, but database time rose from " + ms(b.dbMs()) + " to " + ms(e.dbMs())
                    + ". The work per request is the cause, not the " + setting + ".";
            case CAPACITY -> "More capacity helps: " + with + " the wait fell from " + ms(b.waitMs()) + " to " + ms(e.waitMs())
                    + " per request and the average time from " + ms(b.avgMs()) + " to " + ms(e.avgMs())
                    + ", while database time stayed near " + ms(b.dbMs()) + " (now " + ms(e.dbMs()) + ").";
            case NO_EFFECT -> "No effect: " + with + " the wait went from " + ms(b.waitMs()) + " (" + pct(b.waitShare())
                    + " of the time) to " + ms(e.waitMs()) + " per request. The " + setting + " is not the bottleneck.";
            case INCONCLUSIVE -> "Inconclusive: " + v.reason() + ".";
        };
    }

    static String ms(double v) {
        if (Math.abs(v) >= 1 || v == Math.rint(v)) return Math.round(v) + " ms";
        return String.format(Locale.ROOT, "%.1f ms", v);
    }

    static String pct(double share) {
        double p = Math.round(share * 1000) / 10.0;
        return (p == Math.rint(p) ? Long.toString((long) p) : String.format(Locale.ROOT, "%.1f", p)) + "%";
    }

    private static String users(int n) {
        return n + (n == 1 ? " user" : " users");
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }
}
