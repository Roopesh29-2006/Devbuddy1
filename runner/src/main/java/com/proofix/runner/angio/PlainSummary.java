package com.proofix.runner.angio;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * The summary a non-engineer can read, e.g. "Sent 50 virtual users to reports for 60 seconds.
 * Average reports time: 38 ms (slowest 5%: 91 ms). Requests: 7900, about 130 per second.
 * Errors: 0. Each report made 42 database calls (counted on 790 sampled requests)."
 * Times and request counts cover every request; the database count comes from the traced
 * (sampled) ones. When fewer traces arrive than the sample ratio predicts, or none, it says so
 * instead of guessing.
 */
public final class PlainSummary {
    private PlainSummary() {}

    /** Without sampling: below this share of requests traced, the traced count is shown. */
    static final double TRACED_ENOUGH = 0.9;
    /** With at least this many expected traces, fewer than {@link #ARRIVED_ENOUGH} of them is flagged. */
    static final double MIN_EXPECTED = 100;
    static final double ARRIVED_ENOUGH = 0.8;

    /** {@code sampleRatio}: the share of requests the agent traces (1.0 = all). */
    public static String of(String path, int users, Duration duration, LoadGenerator.Result load, TraceFile.Measure trace,
                            double sampleRatio) {
        String thing = noun(path);
        StringBuilder s = new StringBuilder();
        s.append("Sent ").append(users).append(users == 1 ? " virtual user" : " virtual users").append(" to ")
                .append(thing).append(" for ").append(duration(duration)).append(". ");
        if (load.requests() == 0) {
            return s.append("No request finished, so there is nothing to measure.").toString();
        }
        if (load.answered() == 0) {
            return s.append("The app's rate limiter answered every request (").append(load.rateLimited())
                    .append("), so there is nothing to time: its protection working, not the app breaking.").toString();
        }
        s.append("Average ").append(thing.equals("the endpoint") ? "response" : thing).append(" time: ")
                .append(time(load.latency().avgNanos())).append(" (slowest 5%: ")
                .append(time(load.latency().p95Nanos())).append("). ");
        s.append("Requests: ").append(load.requests()).append(", about ")
                .append(String.format(Locale.ROOT, "%.0f", load.requestsPerSecond())).append(" per second. ");
        s.append("Errors: ").append(load.errors());
        if (load.errors() > 0) {
            s.append(" (").append(String.format(Locale.ROOT, "%.1f", 100.0 * load.errors() / load.answered()))
                    .append("%, mostly ").append(mostCommon(load.errorsByKind())).append(")");
        }
        s.append(". ");
        if (load.rateLimited() > 0) {
            s.append("Rate-limited: ").append(load.rateLimited()).append(" (the app's limiter answered; not counted as"
                    + " errors or in the times). ");
        }
        if (trace == null || trace.tracedRequests() == 0) {
            s.append("No traces were recorded for this endpoint, so database calls could not be counted.");
        } else {
            long calls = Math.round(trace.dbCallsAvg());
            s.append("Each ").append(thing.equals("the endpoint") ? "request" : thing).append(" made ")
                    .append(trace.dbCallsMin() == trace.dbCallsMax() ? "" : "about ")
                    .append(calls).append(calls == 1 ? " database call" : " database calls");
            if (sampleRatio < 1.0) {
                s.append(" (counted on ").append(trace.tracedRequests()).append(" sampled requests, ")
                        .append(ratio(sampleRatio)).append(" of requests traced)");
            } else if (trace.tracedRequests() < TRACED_ENOUGH * load.answered()) {
                s.append(" (from ").append(trace.tracedRequests()).append(" of ").append(load.answered())
                        .append(" requests traced)");
            }
            s.append('.');
            double expected = load.answered() * sampleRatio; // the app's own answers (none when rate-limited)
            if (sampleRatio < 1.0 && expected >= MIN_EXPECTED && trace.tracedRequests() < ARRIVED_ENOUGH * expected) {
                s.append(" Fewer traces arrived than expected (").append(trace.tracedRequests()).append(" of about ")
                        .append(Math.round(expected)).append("): the measuring agent may have dropped some, so the"
                                + " database count may be low.");
            }
        }
        if (load.stoppedAtRequestCap()) {
            s.append(" The run stopped early at the ").append(LoadGenerator.MAX_REQUESTS).append("-request limit.");
        }
        return s.toString();
    }

    /** "2%", "0.1%", "10%". */
    public static String ratio(double r) {
        String s = String.format(Locale.ROOT, "%.3f", 100 * r).replaceAll("0+$", "").replaceAll("\\.$", "");
        return s + "%";
    }

    /** The last literal path segment as a word ("/api/reports" -> "reports"), else "the endpoint". */
    public static String noun(String path) {
        String[] parts = path.replaceAll("[?#].*", "").split("/");
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i];
            if (p.isEmpty() || p.startsWith("{") || p.matches("\\d+")) continue; // "/people/7" is about people
            if (i > 0 && p.contains("-") && parts[i - 1].matches("\\d+")) continue; // "/topic/7/hello-all" is about a topic
            String word = p.replaceAll("[^A-Za-z0-9 ]", " ").trim().replaceAll(" +", " ");
            if (!word.isEmpty() && word.length() <= 40) return word.toLowerCase(Locale.ROOT);
        }
        return "the endpoint";
    }

    public static String time(long nanos) {
        double ms = nanos / 1e6;
        if (ms < 9.95) return String.format(Locale.ROOT, "%.1f ms", ms);
        if (ms < 999.5) return String.format(Locale.ROOT, "%.0f ms", ms);
        return String.format(Locale.ROOT, "%.1f s", ms / 1000);
    }

    public static String duration(Duration d) {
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
