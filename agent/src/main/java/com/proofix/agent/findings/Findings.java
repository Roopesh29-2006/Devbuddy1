package com.proofix.agent.findings;

import com.proofix.agent.tools.Names;
import com.proofix.agent.tools.ToolException;
import com.proofix.runner.angio.PlainSummary;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Pattern detection, in our code (not the model), from one run's measurements (the answer of
 * {@link RunQueries#hotspots}). The thresholds are named constants; each is strict ("more than")
 * except {@link #SLOW_MAX_CALLS} ("at most"):
 * <ul>
 *   <li>{@code MANY_DB_CALLS} (possible cause): more than {@value #MANY_CALLS} database calls per request;</li>
 *   <li>{@code POOL_WAIT} (symptom): the wait for a database connection is more than
 *       {@value #POOL_WAIT_SHARE} of the request time;</li>
 *   <li>{@code SLOW_DB_STEP} (possible cause): a step that uses a database (or the database itself)
 *       with at most {@value #SLOW_MAX_CALLS} calls per request and more than {@value #SLOW_CALL_MS} ms per call;</li>
 *   <li>{@code UNEXPLAINED_TIME} (limit): more than {@value #UNEXPLAINED_SHARE} of the time could not be
 *       matched to any traced call.</li>
 * </ul>
 * Possible causes come first, then symptoms, then limits. A run without traced requests has none.
 */
public final class Findings {
    private Findings() {}

    public static final double MANY_CALLS = com.proofix.agent.Thresholds.MANY_DB_CALLS_PER_REQUEST;
    public static final double POOL_WAIT_SHARE = com.proofix.agent.Thresholds.POOL_WAIT_SHARE;
    public static final double SLOW_MAX_CALLS = com.proofix.agent.Thresholds.SLOW_STEP_MAX_CALLS;
    public static final double SLOW_CALL_MS = com.proofix.agent.Thresholds.SLOW_STEP_MS_PER_CALL;
    public static final double UNEXPLAINED_SHARE = com.proofix.agent.Thresholds.UNEXPLAINED_SHARE;

    public static final String MANY_DB_CALLS = "MANY_DB_CALLS";
    public static final String POOL_WAIT = "POOL_WAIT";
    /** The answer leaves in very many tiny pieces, and sending them takes a large part of the request (measured for Python apps). */
    public static final String SMALL_PIECES = "SMALL_PIECES";
    public static final String SLOW_DB_STEP = "SLOW_DB_STEP";
    public static final String UNEXPLAINED_TIME = "UNEXPLAINED_TIME";
    /** Database calls that are slow only with more users: the query itself isn't slow. */
    public static final String DB_SLOWER_UNDER_LOAD = "DB_SLOWER_UNDER_LOAD";

    /** The findings of one run, from its hotspots answer. */
    public static List<Finding> from(Map<String, Object> answer) {
        List<Finding> causes = new ArrayList<>();
        List<Finding> symptoms = new ArrayList<>();
        List<Finding> limits = new ArrayList<>();
        Map<?, ?> run = (Map<?, ?>) answer.get("run");
        if (run == null || num(run.get("tracedRequests")) <= 0) return List.of();
        String runId = String.valueOf(run.get("id"));
        String endpoint = String.valueOf(answer.get("endpoint"));
        String per = per(endpoint);
        List<Map<?, ?>> hot = new ArrayList<>();
        for (Object o : (List<?>) answer.get("hotspots")) hot.add((Map<?, ?>) o);

        for (Map<?, ?> h : hot) {
            String label = String.valueOf(h.get("label"));
            String key = String.valueOf(h.get("key"));
            double calls = num(h.get("callsPerRequest"));
            if (label.equals("Datastore")) {
                if (calls > MANY_CALLS) causes.add(manyCalls(runId, h, hot, per));
                double self = num(h.get("selfMsPerRequest"));
                if (calls > 0 && calls <= SLOW_MAX_CALLS && self / calls > SLOW_CALL_MS) {
                    causes.add(slow(runId, key, Names.database(h.get("kind")) + " calls", "selfMsPerRequest", self, calls, per));
                }
            } else if (label.equals("Method")) {
                if (!(h.get("uses") instanceof List<?> uses) || uses.isEmpty()) continue;
                double total = num(h.get("totalMsPerRequest"));
                if (calls > 0 && calls <= SLOW_MAX_CALLS && total / calls > SLOW_CALL_MS) {
                    causes.add(slow(runId, key, Names.step(h.get("class"), h.get("name")), "totalMsPerRequest", total, calls, per));
                }
            } else if (num(h.get("selfShare")) > POOL_WAIT_SHARE) { // the connection pool
                double share = num(h.get("selfShare"));
                Map<String, Double> n = new LinkedHashMap<>();
                n.put("selfShare", share);
                n.put("totalMsPerRequest", num(h.get("totalMsPerRequest")));
                symptoms.add(new Finding(POOL_WAIT, Finding.SYMPTOM, "Requests wait for a free database connection ("
                        + pct(share) + " of time). This shows the line is full, not why - check how long each request "
                        + "holds a connection.", List.of(new Finding.Evidence(runId, "selfShare", key)), n));
            }
        }
        double unmatched = num(run.get("unmatchedShare"));
        if (unmatched > UNEXPLAINED_SHARE) {
            limits.add(new Finding(UNEXPLAINED_TIME, Finding.LIMIT, "DevBuddy can't see where " + pct(unmatched)
                    + " of the time goes.", List.of(new Finding.Evidence(runId, "unmatchedShare", null)),
                    Map.of("unmatchedShare", unmatched)));
        }
        List<Finding> all = new ArrayList<>(causes);
        all.addAll(symptoms);
        all.addAll(limits);
        return all;
    }

    /**
     * {@code found} at {@code users}, checked against the same page with fewer users: a database call that is far below the
     * limit there isn't a slow query. Its time under load includes waiting, for the database or for the app's own busy
     * processor (a Python app calculates for one request at a time), so the query isn't named as the cause.
     */
    public static List<Finding> checkedWithFewerUsers(List<Finding> found, int users, Map<String, Object> light, int fewer) {
        List<Finding> out = new ArrayList<>();
        for (Finding f : found) {
            String node = f.evidence().isEmpty() ? null : f.evidence().get(0).node();
            Double then = f.kind().equals(SLOW_DB_STEP) && node != null ? msPerCall(light, node, f.evidence().get(0).metric()) : null;
            if (then == null || then >= SLOW_CALL_MS / 2) {
                out.add(f);
                continue;
            }
            double now = f.numbers().get("msPerCall");
            out.add(new Finding(DB_SLOWER_UNDER_LOAD, Finding.SYMPTOM, "Database calls take about " + Math.round(now) + " ms each with " + users
                    + " users, but only " + Math.round(then) + " ms with " + fewer + ", so the query itself isn't slow. Under load they wait: "
                    + "for the database, or because the app is busy with its own work.", f.evidence(),
                    Map.of("msPerCall", now, "msPerCallWithFewerUsers", then)));
        }
        return out;
    }

    private static Double msPerCall(Map<String, Object> answer, String node, String metric) {
        for (Object o : (List<?>) answer.get("hotspots")) {
            Map<?, ?> h = (Map<?, ?>) o;
            double calls = num(h.get("callsPerRequest"));
            if (node.equals(String.valueOf(h.get("key"))) && calls > 0) return num(h.get(metric)) / calls;
        }
        return null;
    }

    private static Finding manyCalls(String runId, Map<?, ?> db, List<Map<?, ?>> hot, String per) {
        double calls = num(db.get("callsPerRequest"));
        String kind = String.valueOf(db.get("kind"));
        List<Finding.Evidence> ev = new ArrayList<>();
        ev.add(new Finding.Evidence(runId, "callsPerRequest", String.valueOf(db.get("key"))));
        Map<String, Double> n = new LinkedHashMap<>();
        n.put("callsPerRequest", calls);
        StringBuilder text = new StringBuilder("About ").append(Math.round(calls)).append(" database calls per ").append(per)
                .append(" - possible N+1 pattern (one database call per record).");
        Map<?, ?> busiest = hot.stream()
                .filter(h -> "Method".equals(h.get("label")) && usesObserved(h, kind) && num(h.get("callsPerRequest")) > 1)
                .max(Comparator.comparingDouble((Map<?, ?> h) -> num(h.get("callsPerRequest")))).orElse(null);
        if (busiest != null) {
            double c = num(busiest.get("callsPerRequest"));
            text.append(c >= calls / 2 ? " Most come from " : " The step making the most is ")
                    .append(Names.step(busiest.get("class"), busiest.get("name"))).append(" (").append(count(c)).append(" per ")
                    .append(per).append(").");
            ev.add(new Finding.Evidence(runId, "callsPerRequest", String.valueOf(busiest.get("key"))));
            n.put("stepCallsPerRequest", c);
        }
        return new Finding(MANY_DB_CALLS, Finding.POSSIBLE_CAUSE, text.toString(), ev, n);
    }

    private static boolean usesObserved(Map<?, ?> method, String kind) {
        if (!(method.get("uses") instanceof List<?> uses)) return false;
        for (Object u : uses) {
            if (u instanceof Map<?, ?> m && kind.equals(m.get("kind")) && Boolean.TRUE.equals(m.get("observedInRun"))) return true;
        }
        return false;
    }

    private static Finding slow(String runId, String key, String name, String msMetric, double ms, double calls, String per) {
        double perCall = ms / calls;
        Map<String, Double> n = new LinkedHashMap<>();
        n.put("msPerCall", perCall);
        n.put("callsPerRequest", calls);
        n.put(msMetric, ms);
        return new Finding(SLOW_DB_STEP, Finding.POSSIBLE_CAUSE, name + " take" + (name.endsWith(" calls") ? "" : "s")
                + " about " + Math.round(perCall) + " ms per call (" + count(calls) + (calls == 1 ? " call" : " calls")
                + " per " + per + ") - possible slow database step.",
                List.of(new Finding.Evidence(runId, msMetric, key), new Finding.Evidence(runId, "callsPerRequest", key)), n);
    }

    /**
     * The findings of {@code runId} of {@code page} read from the map; empty when the run is not on
     * the map or has no traced requests (an empty list inside means: traced, nothing found).
     */
    public static Optional<List<Finding>> forRun(Path graph, String page, String runId) {
        try {
            Names.Page p = Names.page(page);
            Map<String, Object> answer = RunQueries.hotspots(graph, p.method(), p.path(), runId);
            Map<?, ?> run = (Map<?, ?>) answer.get("run");
            if (run == null || num(run.get("tracedRequests")) <= 0) return Optional.empty();
            return Optional.of(from(answer));
        } catch (GraphQueries.QuestionException | GraphStore.GraphStoreException | ToolException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The word for one request of the page, from its own path ("POST /bookings" -> "booking",
     * "GET /status" -> "status", no word -> "request"): the runner's noun, a plain plural "s" dropped.
     */
    static String per(String endpoint) {
        String path = endpoint.contains(" ") ? endpoint.substring(endpoint.indexOf(' ') + 1) : endpoint;
        // the variable parts of Flask, Django ("<int:id>") and Express (":id") pages are not words
        String noun = PlainSummary.noun(path.replaceAll("/(?:<[^/]*>|:[^/]+)(?=/|$)", ""));
        if (noun.equals("the endpoint")) return "request";
        if (noun.length() > 3 && noun.endsWith("s") && !noun.endsWith("ss") && !noun.endsWith("us") && !noun.endsWith("is")) {
            return noun.substring(0, noun.length() - 1);
        }
        return noun;
    }

    static String pct(double share) {
        double p = Math.round(share * 1000) / 10.0;
        return (p == Math.rint(p) ? Long.toString((long) p) : String.format(Locale.ROOT, "%.1f", p)) + "%";
    }

    /** A count for people: whole from 10 on, else at most one decimal. */
    static String count(double v) {
        if (v >= 10 || v == Math.rint(v)) return Long.toString(Math.round(v));
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }
}
