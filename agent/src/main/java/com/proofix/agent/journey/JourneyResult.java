package com.proofix.agent.journey;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregated metrics for a completed multi-step journey run, including end-to-end journey
 * percentiles and per-step latency/error breakdowns.
 */
public record JourneyResult(
        String name,
        String baseUrl,
        int virtualUsers,
        long durationMs,
        long completedJourneys,
        long failedJourneys,
        double journeyErrorShare,
        double journeyAvgMs,
        double journeyP50Ms,
        double journeyP95Ms,
        double journeyP99Ms,
        double journeysPerSecond,
        long totalRequests,
        double totalRps,
        List<StepMetrics> steps) {

    public JourneyResult {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /** Per-step latency, throughput, and error summary. */
    public record StepMetrics(
            String name,
            String method,
            String path,
            long requests,
            long errors,
            double errorShare,
            double avgMs,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double rps) {

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("method", method);
            m.put("path", path);
            m.put("requests", requests);
            m.put("errors", errors);
            m.put("errorShare", round4(errorShare));
            m.put("avgMs", round1(avgMs));
            m.put("p50Ms", round1(p50Ms));
            m.put("p95Ms", round1(p95Ms));
            m.put("p99Ms", round1(p99Ms));
            m.put("rps", round1(rps));
            return m;
        }
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("baseUrl", baseUrl);
        m.put("virtualUsers", virtualUsers);
        m.put("durationMs", durationMs);
        m.put("completedJourneys", completedJourneys);
        m.put("failedJourneys", failedJourneys);
        m.put("journeyErrorShare", round4(journeyErrorShare));
        m.put("journeyAvgMs", round1(journeyAvgMs));
        m.put("journeyP50Ms", round1(journeyP50Ms));
        m.put("journeyP95Ms", round1(journeyP95Ms));
        m.put("journeyP99Ms", round1(journeyP99Ms));
        m.put("journeysPerSecond", round1(journeysPerSecond));
        m.put("totalRequests", totalRequests);
        m.put("totalRps", round1(totalRps));
        m.put("steps", steps.stream().map(StepMetrics::toJson).toList());
        return m;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
