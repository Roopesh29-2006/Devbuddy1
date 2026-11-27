package com.proofix.agent.report;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The final report, as structured data the model returns and our code checks and renders.
 * Two shapes:
 * <ul>
 *   <li>{@code problem}: problem, rootCause (+ status measured|hypothesis), evidence, proposedFix, proof;</li>
 *   <li>{@code healthy}: verdict, whyItHoldsUp, evidence, limits, watchOuts.</li>
 * </ul>
 * Both may carry {@code limits} and {@code stillUnknown}. Every claim carries evidence
 * references: a run metric ({@code runId} + {@code metric}, optionally the {@code node} the
 * metric belongs to) or a map node ({@code node}). {@code value} is the number the claim relies
 * on; the evidence guard ({@link ReportValidator}) compares it with the stored measurement.
 *
 * <p>{@code proof} stays in the schema for compatibility, but the model's proof is ignored: our
 * code renders "Not yet tested" until proof runs exist. A claim our code removed has status
 * {@value Claim#REMOVED}; the proposed fix always has status {@value Claim#UNTESTED}.
 */
public record Report(int schemaVersion, String shape, String page, Claim problem, Claim rootCause, List<Claim> evidence,
                     Claim proposedFix, List<Claim> proof, Claim verdict, List<Claim> whyItHoldsUp, List<String> limits,
                     List<Claim> watchOuts, List<String> stillUnknown) {

    public static final int SCHEMA_VERSION = 1;
    public static final String PROBLEM = "problem";
    public static final String HEALTHY = "healthy";
    /** The root cause's statuses. */
    public static final Set<String> STATUSES = Set.of("measured", "hypothesis");

    /** Run-level metrics (a ref without a node). */
    public static final Set<String> RUN_METRICS = Set.of("avgMs", "p95Ms", "errors", "rateLimited", "requests",
            "tracedRequests", "unmatchedShare", "poolSize", "users");
    /** Metrics of one step, database, pool or the page's own time in a run (a ref with a node). */
    public static final Set<String> NODE_METRICS = Set.of("callsPerRequest", "totalMsPerRequest", "selfMsPerRequest", "selfShare");

    public record Ref(String runId, String metric, String node, Double value) {
        public boolean isRunMetric() {
            return runId != null;
        }
    }

    /** {@code status}: measured|hypothesis on rootCause, {@value #UNTESTED} on proposedFix, {@value #REMOVED} on a removed claim. */
    public record Claim(String text, List<Ref> evidence, String status) {
        public static final String REMOVED = "removed";
        public static final String UNTESTED = "proposed (untested)";
        public static final String REMOVED_TEXT = "Removed: a claim not backed by measurements.";

        public Claim {
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }

        public static Claim removed() {
            return new Claim(REMOVED_TEXT, List.of(), REMOVED);
        }

        public boolean isRemoved() {
            return REMOVED.equals(status);
        }

        public Claim withStatus(String s) {
            return new Claim(text, evidence, s);
        }
    }

    /** A claim with its place: {@code section} ("problem", "evidence", ...) and {@code index} (0 for a single claim). */
    public record Placed(String section, int index, Claim claim) {
        public String where() {
            return switch (section) {
                case "problem", "rootCause", "proposedFix", "verdict" -> section;
                default -> section + "[" + index + "]";
            };
        }
    }

    public Report {
        evidence = copy(evidence);
        proof = copy(proof);
        whyItHoldsUp = copy(whyItHoldsUp);
        limits = copy(limits);
        watchOuts = copy(watchOuts);
        stillUnknown = copy(stillUnknown);
    }

    private static <T> List<T> copy(List<T> l) {
        return l == null ? List.of() : List.copyOf(l);
    }

    public boolean isProblem() {
        return PROBLEM.equals(shape);
    }

    /** Every claim the model wrote that counts (not the ignored proof), in report order. */
    public List<Claim> claims() {
        return placed().stream().map(Placed::claim).toList();
    }

    /** Every counted claim with its place, in report order. */
    public List<Placed> placed() {
        List<Placed> all = new ArrayList<>();
        if (isProblem()) {
            one(all, "problem", problem);
            one(all, "rootCause", rootCause);
            many(all, "evidence", evidence);
            one(all, "proposedFix", proposedFix);
        } else {
            one(all, "verdict", verdict);
            many(all, "whyItHoldsUp", whyItHoldsUp);
            many(all, "evidence", evidence);
            many(all, "watchOuts", watchOuts);
        }
        return all;
    }

    private static void one(List<Placed> l, String section, Claim c) {
        if (c != null) l.add(new Placed(section, 0, c));
    }

    private static void many(List<Placed> l, String section, List<Claim> cs) {
        for (int i = 0; i < cs.size(); i++) l.add(new Placed(section, i, cs.get(i)));
    }

    /** This report with the claims at {@code where} (see {@link Placed#where()}) replaced by {@link Claim#removed()}. */
    public Report withRemoved(java.util.Set<String> where) {
        return new Report(schemaVersion, shape, page, gone(where, "problem", problem), gone(where, "rootCause", rootCause),
                gone(where, "evidence", evidence), gone(where, "proposedFix", proposedFix), proof, gone(where, "verdict", verdict),
                gone(where, "whyItHoldsUp", whyItHoldsUp), limits, gone(where, "watchOuts", watchOuts), stillUnknown);
    }

    private static Claim gone(java.util.Set<String> where, String section, Claim c) {
        return c != null && where.contains(section) ? Claim.removed() : c;
    }

    private static List<Claim> gone(java.util.Set<String> where, String section, List<Claim> cs) {
        List<Claim> out = new ArrayList<>();
        for (int i = 0; i < cs.size(); i++) out.add(where.contains(section + "[" + i + "]") ? Claim.removed() : cs.get(i));
        return out;
    }

    /** This report with every evidence reference of every claim passed through {@code f}. */
    public Report withRefs(java.util.function.UnaryOperator<Ref> f) {
        java.util.function.UnaryOperator<Claim> c = x -> x == null ? null
                : new Claim(x.text(), x.evidence().stream().map(f).toList(), x.status());
        java.util.function.Function<List<Claim>, List<Claim>> l = xs -> xs.stream().map(c).toList();
        return new Report(schemaVersion, shape, page, c.apply(problem), c.apply(rootCause), l.apply(evidence),
                c.apply(proposedFix), proof, c.apply(verdict), l.apply(whyItHoldsUp), limits, l.apply(watchOuts), stillUnknown);
    }

    public Report withRootCause(Claim c) {
        return new Report(schemaVersion, shape, page, problem, c, evidence, proposedFix, proof, verdict, whyItHoldsUp,
                limits, watchOuts, stillUnknown);
    }

    public Report withProposedFix(Claim c) {
        return new Report(schemaVersion, shape, page, problem, rootCause, evidence, c, proof, verdict, whyItHoldsUp,
                limits, watchOuts, stillUnknown);
    }

    public Report withLimits(List<String> newLimits) {
        return new Report(schemaVersion, shape, page, problem, rootCause, evidence, proposedFix, proof, verdict, whyItHoldsUp,
                newLimits, watchOuts, stillUnknown);
    }

    // --- from the model's arguments ------------------------------------------------------------

    /** Parses the tool arguments; every shape problem goes into {@code problems} (nothing is guessed). */
    public static Report parse(Map<String, Object> a, List<String> problems) {
        String shape = text(a.get("shape"));
        if (shape == null || !(shape.equals(PROBLEM) || shape.equals(HEALTHY))) {
            problems.add("shape must be \"problem\" or \"healthy\"");
        }
        String page = text(a.get("page"));
        if (page == null) problems.add("page is required");
        boolean problem = PROBLEM.equals(shape);
        Claim pr = claim(a, "problem", problem, problems);
        Claim rc = claim(a, "rootCause", problem, problems);
        // a missing status is not a shape problem: the validator makes it a hypothesis (Set.of(...).contains(null) throws)
        if (problem && rc != null && rc.status() != null && !STATUSES.contains(rc.status())) {
            problems.add("rootCause.status must be \"measured\" or \"hypothesis\"");
        }
        List<Claim> ev = claims(a, "evidence", true, problems);
        Claim fix = claim(a, "proposedFix", problem, problems);
        List<Claim> proof = List.of(); // the model's proof is ignored: no before/after run exists yet
        Claim verdict = claim(a, "verdict", HEALTHY.equals(shape), problems);
        List<Claim> why = claims(a, "whyItHoldsUp", HEALTHY.equals(shape), problems);
        List<String> limits = strings(a, "limits", HEALTHY.equals(shape), problems);
        List<Claim> watch = claims(a, "watchOuts", HEALTHY.equals(shape), problems);
        List<String> unknown = strings(a, "stillUnknown", false, problems);
        return new Report(SCHEMA_VERSION, shape, page, pr, rc, ev, fix, proof, verdict, why, limits, watch, unknown);
    }

    private static String text(Object o) {
        return o instanceof String s && !s.isBlank() ? s.strip() : null;
    }

    private static Claim claim(Map<String, Object> a, String name, boolean required, List<String> problems) {
        Object o = a.get(name);
        if (o == null) {
            if (required) problems.add(name + " is required");
            return null;
        }
        return claim(o, name, problems);
    }

    static final int MAX_TEXT = com.proofix.agent.Thresholds.MAX_CLAIM_TEXT;

    private static Claim claim(Object o, String where, List<String> problems) {
        if (!(o instanceof Map<?, ?> m)) {
            problems.add(where + " must be an object with text and evidence");
            return null;
        }
        String text = text(m.get("text"));
        if (text == null) problems.add(where + ".text is required");
        else if (text.length() > MAX_TEXT) problems.add(where + ".text is longer than " + MAX_TEXT + " characters");
        List<Ref> refs = new ArrayList<>();
        Object ev = m.get("evidence");
        if (!(ev instanceof List<?> l) || l.isEmpty()) {
            problems.add(where + " needs at least one evidence reference (a runId + metric, or a node id)");
        } else {
            for (int i = 0; i < l.size(); i++) {
                Ref r = ref(l.get(i), where + ".evidence[" + i + "]", problems);
                if (r != null) refs.add(r);
            }
        }
        String status = text(m.get("status"));
        return new Claim(text, refs, status == null ? null : status.toLowerCase(Locale.ROOT));
    }

    private static Ref ref(Object o, String where, List<String> problems) {
        if (!(o instanceof Map<?, ?> m)) {
            problems.add(where + " must be an object");
            return null;
        }
        String runId = text(m.get("runId"));
        String metric = text(m.get("metric"));
        String node = text(m.get("node"));
        Double value = m.get("value") instanceof Number n ? n.doubleValue() : null;
        if (runId == null && node == null) {
            problems.add(where + " needs a runId + metric, or a node id");
            return null;
        }
        if (runId != null && metric == null) {
            problems.add(where + " has a runId but no metric");
            return null;
        }
        if (runId == null && metric != null) {
            problems.add(where + " has a metric but no runId");
            return null;
        }
        return new Ref(runId, metric, node, value);
    }

    private static List<Claim> claims(Map<String, Object> a, String name, boolean required, List<String> problems) {
        Object o = a.get(name);
        if (o == null || (o instanceof List<?> l0 && l0.isEmpty())) {
            if (required) problems.add(name + " needs at least one entry");
            return List.of();
        }
        if (!(o instanceof List<?> l)) {
            problems.add(name + " must be a list");
            return List.of();
        }
        List<Claim> out = new ArrayList<>();
        for (int i = 0; i < l.size(); i++) {
            Claim c = claim(l.get(i), name + "[" + i + "]", problems);
            if (c != null) out.add(c);
        }
        return out;
    }

    private static List<String> strings(Map<String, Object> a, String name, boolean required, List<String> problems) {
        Object o = a.get(name);
        if (o == null || (o instanceof List<?> l0 && l0.isEmpty())) {
            if (required) problems.add(name + " needs at least one entry");
            return List.of();
        }
        if (!(o instanceof List<?> l)) {
            problems.add(name + " must be a list of text");
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object x : l) {
            String t = text(x);
            if (t == null) problems.add(name + " must hold only non-empty text");
            else out.add(t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) : t);
        }
        return out;
    }

    // --- to JSON (saved chat) ------------------------------------------------------------------

    public Map<String, Object> toJson() {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("schemaVersion", schemaVersion);
        j.put("shape", shape);
        j.put("page", page);
        if (isProblem()) {
            j.put("problem", json(problem));
            j.put("rootCause", json(rootCause));
            j.put("evidence", jsonList(evidence));
            j.put("proposedFix", json(proposedFix));
            j.put("proof", jsonList(proof));
        } else {
            j.put("verdict", json(verdict));
            j.put("whyItHoldsUp", jsonList(whyItHoldsUp));
            j.put("evidence", jsonList(evidence));
            j.put("watchOuts", jsonList(watchOuts));
        }
        j.put("limits", limits);
        j.put("stillUnknown", stillUnknown);
        return j;
    }

    private static List<Object> jsonList(List<Claim> cs) {
        List<Object> out = new ArrayList<>();
        for (Claim c : cs) out.add(json(c));
        return out;
    }

    private static Map<String, Object> json(Claim c) {
        if (c == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", c.text());
        if (c.status() != null) m.put("status", c.status());
        List<Object> refs = new ArrayList<>();
        for (Ref r : c.evidence()) {
            Map<String, Object> x = new LinkedHashMap<>();
            if (r.runId() != null) x.put("runId", r.runId());
            if (r.metric() != null) x.put("metric", r.metric());
            if (r.node() != null) x.put("node", r.node());
            if (r.value() != null) x.put("value", r.value());
            refs.add(x);
        }
        m.put("evidence", refs);
        return m;
    }
}
