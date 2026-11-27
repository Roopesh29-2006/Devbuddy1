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
    public record Metrics(int users, String runId, double avgMs, double p95Ms, double waitMs, double waitShare, double dbMs,
                          double errorShare, boolean traced, String poolNode) {
        public Metrics(int users, String runId, double avgMs, double p95Ms, double waitMs, double waitShare, double dbMs,
                       double errorShare, boolean traced) {
            this(users, runId, avgMs, p95Ms, waitMs, waitShare, dbMs, errorShare, traced, null);
        }

        public double otherMs() {
            return Math.max(0, avgMs - waitMs - dbMs);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runId", runId);
            m.put("avgMs", round1(avgMs));
            m.put("p95Ms", round1(p95Ms));
            m.put("poolWaitMsPerRequest", round1(waitMs));
            m.put("poolWaitShare", Math.round(waitShare * 1000) / 1000.0);
            m.put("databaseMsPerRequest", round1(dbMs));
            m.put("otherMsPerRequest", round1(otherMs()));
            m.put("errorShare", errorShare);
            m.put("traced", traced);
            return m;
        }

        /** From a run's hotspots answer ({@code RunQueries.hotspots}); {@code answer} null: not traced. */
        public static Metrics of(int users, String runId, double errorShare, double levelAvgMs, double levelP95Ms,
                                 Map<String, Object> answer) {
            if (answer == null || !(answer.get("run") instanceof Map<?, ?> run) || num(run.get("tracedRequests")) <= 0) {
                return new Metrics(users, runId, levelAvgMs, levelP95Ms, 0, 0, 0, errorShare, false);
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
            double p95 = run.get("p95Ms") instanceof Number n ? n.doubleValue() : levelP95Ms;
            return new Metrics(users, runId, avg, p95, wait, share, db, errorShare, true, pool);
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
     * What the experiment changed, for the summary: the setting's short noun ("pool"), the value tried,
     * the value before, and the chat's response-time target (slowest 5% under it).
     */
    public record Change(String noun, int value, int current, int targetP95Ms) {}

    /**
     * Compares the levels of two step-ups ({@code run_stepup} result levels: users, runId, avgMs, p95Ms,
     * errorShare) of the same page, reading each run's hotspots through {@code hotspots} (null: not on the map).
     */
    public static Result compare(List<? extends Map<?, ?>> baseline, List<? extends Map<?, ?>> experiment,
                                 Function<String, Map<String, Object>> hotspots, Change change) {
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
        return new Result(pairs, top[0].users(), v, summary(v, top[0], top[1], change));
    }

    private static Metrics metrics(Map<?, ?> level, Function<String, Map<String, Object>> hotspots) {
        String id = level.get("runId") instanceof String s ? s : null;
        return Metrics.of((int) num(level.get("users")), id, num(level.get("errorShare")), num(level.get("avgMs")),
                num(level.get("p95Ms")), id == null ? null : hotspots.apply(id));
    }

    /**
     * The code-written summary: both sides, rounded for people. The setting and its two values, the
     * slowest 5% at the compared level before and after and the target after, database time per request
     * and the connection wait's share before and after, then what that means. QUEUE_MOVED reads: "A bigger
     * pool (V instead of C) improved the slowest 5% at U users from B to A ms, still above your T ms target.
     * Database time per request rose from B to A ms and the connection wait fell from B% to A% of the time,
     * so the wait moved into the database. More connections do not remove the work per request."
     */
    static String summary(Verdict v, Metrics b, Metrics e, Change c) {
        String what = (c.value() >= c.current() ? "A bigger " : "A smaller ") + c.noun() + " (" + c.value() + " instead of "
                + c.current() + ")";
        String at = "the slowest 5% at " + users(b.users());
        double p95Change = drop(b.p95Ms(), e.p95Ms());
        String p95 = p95Change >= Thresholds.EXPERIMENT_NOTICEABLE_CHANGE
                ? "improved " + at + " from " + whole(b.p95Ms()) + " to " + ms(e.p95Ms())
                : p95Change <= -Thresholds.EXPERIMENT_NOTICEABLE_CHANGE
                ? "made " + at + " worse, from " + whole(b.p95Ms()) + " to " + ms(e.p95Ms())
                : "barely changed " + at + " (" + whole(b.p95Ms()) + " to " + ms(e.p95Ms()) + ")";
        String target = target(b.p95Ms(), e.p95Ms(), c.targetP95Ms());
        String db = "Database time per request " + change(b.dbMs(), e.dbMs());
        String wait = "the connection wait " + (Math.abs(b.waitShare() - e.waitShare()) * 100 < 1 && b.waitShare() > 0
                ? "stayed at " + pct(b.waitShare()) + " of the time (" + pct(e.waitShare()) + " after)"
                : (e.waitShare() < b.waitShare() ? "fell" : "rose") + " from " + pct(b.waitShare()) + " to " + pct(e.waitShare())
                + " of the time");
        return switch (v.kind()) {
            case QUEUE_MOVED -> what + " " + p95 + ", " + target + ". " + db + " and " + wait
                    + ", so the wait moved into the database. More connections do not remove the work per request.";
            case CAPACITY -> what + " " + p95 + ", " + target + ". " + db + " and " + wait
                    + ", so requests were waiting for too few connections.";
            case NO_EFFECT -> what + " " + p95 + ", " + target + ". " + db + " and " + wait + ", so the " + c.noun()
                    + " is not the bottleneck.";
            case INCONCLUSIVE -> "Inconclusive: " + v.reason() + ". " + what + " changed " + at + " from " + whole(b.p95Ms())
                    + " to " + ms(e.p95Ms()) + " (" + target + "); " + (b.traced() && e.traced()
                    ? "database time per request " + whole(b.dbMs()) + " to " + ms(e.dbMs()) + "; connection wait "
                    + pct(b.waitShare()) + " to " + pct(e.waitShare()) + " of the time."
                    : "database time and connection wait were not traced.");
        };
    }

    /** "rose from 75 to 210 ms", "fell from ...", or "stayed near 100 ms (110 ms after)". */
    private static String change(double before, double after) {
        double r = rise(before, after);
        if (Math.abs(r) < Thresholds.EXPERIMENT_NOTICEABLE_CHANGE) return "stayed near " + ms(before) + " (" + ms(after) + " after)";
        return (r > 0 ? "rose" : "fell") + " from " + whole(before) + " to " + ms(after);
    }

    /** "still above your 500 ms target", "now within ...", "within ...", "now above ...". */
    private static String target(double before, double after, int target) {
        if (after < target) return (before < target ? "within" : "now within") + " your " + target + " ms target";
        return (before < target ? "now above" : "still above") + " your " + target + " ms target";
    }

    /** A number of ms without its unit ("883"), for "from 883 to 669 ms". */
    private static String whole(double v) {
        String s = ms(v);
        return s.substring(0, s.length() - 3);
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
