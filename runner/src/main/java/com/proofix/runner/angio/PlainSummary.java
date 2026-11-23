package com.proofix.runner.angio;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * The summary a non-engineer can read, e.g. "Sent 50 virtual users to checkout for 60 seconds.
 * Average checkout time: 38 ms (slowest 5%: 91 ms). Requests: 7900, about 130 per
 * second. Errors: 0. Each checkout made about 53
 * database calls." When too few requests were traced, it says so instead of guessing.
 */
public final class PlainSummary {
    private PlainSummary() {}

    /** Below this share of requests traced, the database figure is reported as uncertain. */
    static final double TRACED_ENOUGH = 0.9;

    public static String of(String path, int users, Duration duration, LoadGenerator.Result load, TraceFile.Measure trace) {
        String thing = noun(path);
        StringBuilder s = new StringBuilder();
        s.append("Sent ").append(users).append(users == 1 ? " virtual user" : " virtual users").append(" to ")
                .append(thing).append(" for ").append(duration(duration)).append(". ");
        if (load.requests() == 0) {
            return s.append("No request finished, so there is nothing to measure.").toString();
        }
        s.append("Average ").append(thing.equals("the endpoint") ? "response" : thing).append(" time: ")
                .append(time(load.latency().avgNanos())).append(" (slowest 5%: ")
                .append(time(load.latency().p95Nanos())).append("). ");
        s.append("Requests: ").append(load.requests()).append(", about ")
                .append(String.format(Locale.ROOT, "%.0f", load.requestsPerSecond())).append(" per second. ");
        s.append("Errors: ").append(load.errors());
        if (load.errors() > 0) {
            s.append(" (").append(String.format(Locale.ROOT, "%.1f", 100.0 * load.errors() / load.requests()))
                    .append("%, mostly ").append(mostCommon(load.errorsByKind())).append(")");
        }
        s.append(". ");
        if (trace == null || trace.tracedRequests() == 0) {
            s.append("No traces were recorded for this endpoint, so database calls could not be counted.");
        } else {
            long calls = Math.round(trace.dbCallsAvg());
            s.append("Each ").append(thing.equals("the endpoint") ? "request" : thing).append(" made ")
                    .append(trace.dbCallsMin() == trace.dbCallsMax() ? "" : "about ")
                    .append(calls).append(calls == 1 ? " database call" : " database calls");
            if (trace.tracedRequests() < TRACED_ENOUGH * load.requests()) {
                s.append(" (from ").append(trace.tracedRequests()).append(" of ").append(load.requests())
                        .append(" requests traced)");
            }
            s.append('.');
        }
        if (load.stoppedAtRequestCap()) {
            s.append(" The run stopped early at the ").append(LoadGenerator.MAX_REQUESTS).append("-request limit.");
        }
        return s.toString();
    }

    /** The last literal path segment as a word ("/api/checkout" -> "checkout"), else "the endpoint". */
    static String noun(String path) {
        String[] parts = path.split("/");
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i];
            if (p.isEmpty() || p.startsWith("{")) continue;
            String word = p.replaceAll("[^A-Za-z0-9 ]", " ").trim().replaceAll(" +", " ");
            if (!word.isEmpty() && word.length() <= 40) return word.toLowerCase(Locale.ROOT);
        }
        return "the endpoint";
    }

    static String time(long nanos) {
        double ms = nanos / 1e6;
        if (ms < 9.95) return String.format(Locale.ROOT, "%.1f ms", ms);
        if (ms < 999.5) return String.format(Locale.ROOT, "%.0f ms", ms);
        return String.format(Locale.ROOT, "%.1f s", ms / 1000);
    }

    static String duration(Duration d) {
        long s = d.toSeconds();
        if (s >= 120 && s % 60 == 0) return (s / 60) + " minutes";
        if (s >= 1) return s + (s == 1 ? " second" : " seconds");
        return d.toMillis() + " ms";
    }

    private static String mostCommon(Map<String, Long> kinds) {
        String best = null;
        long n = -1;
        for (Map.Entry<String, Long> e : kinds.entrySet()) {
            if (e.getValue() > n) {
                best = e.getKey();
                n = e.getValue();
            }
        }
        if (best == null) return "unknown";
        return best.matches("\\d+") ? "HTTP " + best : best;
    }
}
