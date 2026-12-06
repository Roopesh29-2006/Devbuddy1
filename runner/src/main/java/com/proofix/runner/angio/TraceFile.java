package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads an OTLP JSON trace file (one JSON object per line: {@code {"resourceSpans":[...]}} from
 * the file exporter, or one {@code {"resource":..,"scopeSpans":[..]}} per line from
 * logging-otlp) and measures one endpoint: its SERVER spans that started at or after
 * {@code sinceEpochNanos}, and per such request (trace) the number of database calls: CLIENT
 * spans with {@code db.system} or {@code db.system.name}. Lines that are not valid JSON are
 * counted and skipped. Only span names, kinds, ids, times and the attributes named here are
 * read; SQL text and other attribute values are never kept.
 */
public final class TraceFile {
    private TraceFile() {}

    static final int KIND_SERVER = 2;
    static final int KIND_CLIENT = 3;
    /** Distinct traces tracked at most (memory bound); more are counted as untracked. */
    static final int MAX_TRACES = 2_000_000;
    static final long MAX_FILE_BYTES = 8L * 1024 * 1024 * 1024;

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param tracedRequests SERVER spans of the endpoint in the window
     * @param dbCallsAvg     database calls per traced request (0 when none traced)
     * @param serverLatency  the server-side duration of those requests
     * @param badLines       lines skipped because they were not valid OTLP JSON
     * @param untrackedSpans DB spans not counted because {@link #MAX_TRACES} was reached
     */
    public record Measure(long tracedRequests, double dbCallsAvg, long dbCallsMin, long dbCallsMax,
                          LatencyStats serverLatency, long badLines, long untrackedSpans) {}

    public static Measure measure(Path file, String method, String route, long sinceEpochNanos) throws AngioException {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new AngioException("trace file not found");
            if (Files.size(file) > MAX_FILE_BYTES) throw new AngioException("trace file is larger than 8 GB");
        } catch (IOException e) {
            throw new AngioException("trace file could not be read");
        }
        String m = method.toUpperCase(Locale.ROOT);
        Map<String, Long> dbByTrace = new HashMap<>();
        Set<String> serverTraces = new HashSet<>();
        List<Long> serverNanos = new ArrayList<>();
        long bad = 0;
        long untracked = 0;
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode root;
                try {
                    root = JSON.readTree(line);
                } catch (IOException e) {
                    bad++;
                    continue;
                }
                List<JsonNode> resources = new ArrayList<>();
                if (root.has("resourceSpans")) root.get("resourceSpans").forEach(resources::add);
                else if (root.has("scopeSpans")) resources.add(root);
                else {
                    bad++;
                    continue;
                }
                for (JsonNode rs : resources) {
                    for (JsonNode ss : rs.path("scopeSpans")) {
                        for (JsonNode span : ss.path("spans")) {
                            int kind = kind(span.path("kind"));
                            String trace = span.path("traceId").asText("");
                            if (trace.isEmpty()) continue;
                            if (kind == KIND_CLIENT && isDb(span)) {
                                if (dbByTrace.size() >= MAX_TRACES && !dbByTrace.containsKey(trace)) {
                                    untracked++;
                                } else {
                                    dbByTrace.merge(trace, 1L, Long::sum);
                                }
                            } else if (kind == KIND_SERVER && matches(span, m, route)) {
                                long start = span.path("startTimeUnixNano").asLong(0);
                                long end = span.path("endTimeUnixNano").asLong(0);
                                if (start >= sinceEpochNanos && serverTraces.add(trace)) {
                                    serverNanos.add(Math.max(0, end - start));
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new AngioException("trace file could not be read");
        }
        long n = serverTraces.size();
        long sum = 0;
        long min = Long.MAX_VALUE;
        long max = 0;
        for (String t : serverTraces) {
            long c = dbByTrace.getOrDefault(t, 0L);
            sum += c;
            min = Math.min(min, c);
            max = Math.max(max, c);
        }
        long[] lat = new long[serverNanos.size()];
        for (int i = 0; i < lat.length; i++) lat[i] = serverNanos.get(i);
        return new Measure(n, n == 0 ? 0 : (double) sum / n, n == 0 ? 0 : min, max, LatencyStats.of(lat), bad, untracked);
    }

    /**
     * One page's database use over its traced requests: {@code page} is "METHOD route"; averages per request of the
     * database calls (CLIENT spans with a db system) and of the time in them, and of the server time.
     */
    public record PageDb(String page, long traced, double dbCallsAvg, double dbMsAvg, double serverMsAvg) {}

    /**
     * Every page's database use from the SERVER spans that started at or after {@code sinceEpochNanos}, most calls
     * per request first. Reads only kinds, ids, times, the method and the route; never SQL text or concrete paths.
     */
    public static List<PageDb> perPage(Path file, long sinceEpochNanos) throws AngioException {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new AngioException("trace file not found");
            if (Files.size(file) > MAX_FILE_BYTES) throw new AngioException("trace file is larger than 8 GB");
        } catch (IOException e) {
            throw new AngioException("trace file could not be read");
        }
        Map<String, long[]> db = new HashMap<>(); // trace -> {calls, nanos}
        Map<String, String> pageOf = new HashMap<>();
        Map<String, Long> serverOf = new HashMap<>();
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode root;
                try {
                    root = JSON.readTree(line);
                } catch (IOException e) {
                    continue;
                }
                List<JsonNode> resources = new ArrayList<>();
                if (root.has("resourceSpans")) root.get("resourceSpans").forEach(resources::add);
                else if (root.has("scopeSpans")) resources.add(root);
                for (JsonNode rs : resources) {
                    for (JsonNode ss : rs.path("scopeSpans")) {
                        for (JsonNode span : ss.path("spans")) {
                            String trace = span.path("traceId").asText("");
                            if (trace.isEmpty()) continue;
                            int kind = kind(span.path("kind"));
                            long start = span.path("startTimeUnixNano").asLong(0);
                            long dur = Math.max(0, span.path("endTimeUnixNano").asLong(0) - start);
                            if (kind == KIND_CLIENT && isDb(span)) {
                                if (db.size() < MAX_TRACES || db.containsKey(trace)) {
                                    long[] c = db.computeIfAbsent(trace, k -> new long[2]);
                                    c[0]++;
                                    c[1] += dur;
                                }
                            } else if (kind == KIND_SERVER && start >= sinceEpochNanos && pageOf.size() < MAX_TRACES) {
                                String page = page(span);
                                if (page != null && pageOf.putIfAbsent(trace, page) == null) serverOf.put(trace, dur);
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new AngioException("trace file could not be read");
        }
        Map<String, double[]> sums = new HashMap<>(); // page -> {n, calls, dbNanos, serverNanos}
        for (Map.Entry<String, String> e : pageOf.entrySet()) {
            double[] s = sums.computeIfAbsent(e.getValue(), k -> new double[4]);
            long[] c = db.getOrDefault(e.getKey(), new long[2]);
            s[0]++;
            s[1] += c[0];
            s[2] += c[1];
            s[3] += serverOf.get(e.getKey());
        }
        List<PageDb> out = new ArrayList<>();
        sums.forEach((p, s) -> out.add(new PageDb(p, (long) s[0], s[1] / s[0], s[2] / s[0] / 1e6, s[3] / s[0] / 1e6)));
        out.sort((a, b) -> Double.compare(b.dbCallsAvg(), a.dbCallsAvg()));
        return out;
    }

    /**
     * "METHOD route" of a SERVER span; null without a method or a route. The concrete path is never used: it may hold
     * ids from the person's data.
     */
    private static String page(JsonNode span) {
        String m = null;
        String route = null;
        for (JsonNode a : span.path("attributes")) {
            switch (a.path("key").asText("")) {
                case "http.request.method", "http.method" -> m = a.path("value").path("stringValue").asText(null);
                case "http.route" -> route = a.path("value").path("stringValue").asText(null);
                default -> { }
            }
        }
        if (m == null || route == null) return null;
        return m.toUpperCase(Locale.ROOT) + " " + route;
    }

    /** OTLP JSON uses the enum number; protobuf JSON may use the name. */
    static int kind(JsonNode k) {
        if (k.isNumber()) return k.asInt();
        return switch (k.asText("")) {
            case "SPAN_KIND_SERVER" -> KIND_SERVER;
            case "SPAN_KIND_CLIENT" -> KIND_CLIENT;
            default -> 0;
        };
    }

    private static boolean isDb(JsonNode span) {
        for (JsonNode a : span.path("attributes")) {
            String k = a.path("key").asText("");
            if (k.equals("db.system") || k.equals("db.system.name")) return true;
        }
        return false;
    }

    /** Method by http.request.method (or legacy http.method); path by http.route, else url.path / http.target. */
    private static boolean matches(JsonNode span, String method, String route) {
        String m = null;
        String httpRoute = null;
        String urlPath = null;
        for (JsonNode a : span.path("attributes")) {
            String k = a.path("key").asText("");
            switch (k) {
                case "http.request.method", "http.method" -> m = a.path("value").path("stringValue").asText(null);
                case "http.route" -> httpRoute = a.path("value").path("stringValue").asText(null);
                case "url.path", "http.target" -> urlPath = a.path("value").path("stringValue").asText(null);
                default -> { }
            }
        }
        if (m == null || !m.equalsIgnoreCase(method)) return false;
        return httpRoute != null ? httpRoute.equals(route) : route.equals(urlPath);
    }
}
