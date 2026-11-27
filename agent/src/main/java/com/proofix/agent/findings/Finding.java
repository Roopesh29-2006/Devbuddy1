package com.proofix.agent.findings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One known problem pattern our code found in a run's measurements. {@code role} says how to use
 * it: a {@value #POSSIBLE_CAUSE} may be named as a measured root cause, a {@value #SYMPTOM} shows
 * that something is wrong but not why, a {@value #LIMIT} says what the measurements cannot show.
 * {@code evidence} holds the references (run + metric + node) the finding rests on, so a report
 * can cite them; {@code numbers} the values the text uses (including derived ones such as ms per
 * call), which the evidence guard accepts.
 */
public record Finding(String kind, String role, String text, List<Evidence> evidence, Map<String, Double> numbers) {

    public static final String POSSIBLE_CAUSE = "possible cause";
    public static final String SYMPTOM = "symptom";
    public static final String LIMIT = "limit";
    /** A setting an experiment showed is not the cause (the work per request is). */
    public static final String NOT_THE_CAUSE_TESTED = "not the cause (tested)";
    /** A setting an experiment showed is not the bottleneck. */
    public static final String NOT_THE_BOTTLENECK_TESTED = "not the bottleneck (tested)";

    /** {@code node} is null for a run-level metric. */
    public record Evidence(String runId, String metric, String node) {}

    public Finding {
        evidence = List.copyOf(evidence);
        numbers = Map.copyOf(numbers);
    }

    public boolean isPossibleCause() {
        return POSSIBLE_CAUSE.equals(role);
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("role", role);
        m.put("text", text);
        List<Object> refs = new ArrayList<>();
        for (Evidence e : evidence) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("runId", e.runId());
            r.put("metric", e.metric());
            if (e.node() != null) r.put("node", e.node());
            refs.add(r);
        }
        m.put("evidence", refs);
        m.put("numbers", new LinkedHashMap<>(new java.util.TreeMap<>(numbers)));
        return m;
    }

    public static List<Object> json(List<Finding> findings) {
        List<Object> out = new ArrayList<>();
        for (Finding f : findings) out.add(f.toJson());
        return out;
    }
}
