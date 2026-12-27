package com.proofix.agent.polyglot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.Thresholds;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What DevBuddy's Python tracing ({@code devbuddy_calls.py}) adds to the traces of one page: which database calls are the
 * same query, the line of the app's own code that makes them, and the wait for a pooled connection. Makes the rules' answers
 * ({@link Findings}) exact; without these extras (Node) it changes nothing.
 */
record CallSites(long traced, double calls, List<Repeated> repeated, boolean known, double waitMs, double serverMs, boolean waitMeasured, Integer poolSize, Sending sending, Work work) {

    CallSites(long traced, double calls, List<Repeated> repeated, boolean known, double waitMs, double serverMs, boolean waitMeasured, Integer poolSize, Sending sending) {
        this(traced, calls, repeated, known, waitMs, serverMs, waitMeasured, poolSize, sending, null);
    }

    /**
     * On average per request, each moment counted once: the time its thread calculated for the app ({@code cpuMs}, over
     * {@code requests}; null when the database's part of it is unknown), the time in the database, and DevBuddy's own time.
     * {@code processes}: how many of the app's processes answered.
     */
    record Work(long requests, Double cpuMs, double dbMs, double ownMs, int processes) {}

    /** A query run at least this often in one request counts as repeated. */
    static final int REPEATS = 5;
    static final int SHOWN = 3;
    /** Waits shorter than this don't matter, whatever their share of a very fast request. */
    static final double MIN_WAIT_MS = 5;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** How the answers left, on average per request that was counted. */
    record Sending(double pieces, double bytes, double sendMs, double totalMs) {
        static final int MANY = 200;
        static final double TINY_BYTES = 256;
        static final double SHARE = 0.2;
        static final double MIN_MS = 20;

        /** Very many tiny pieces that take a large part of the request's time. */
        boolean slow() {
            return pieces >= MANY && bytes / pieces <= TINY_BYTES && sendMs >= MIN_MS && sendMs >= SHARE * totalMs;
        }

        boolean most() {
            return sendMs > totalMs / 2;
        }

        String text() {
            long size = Math.max(1, Math.round(bytes / pieces));
            return "The answer leaves in about " + Math.round(pieces) + " pieces of about " + size + (size == 1 ? " byte" : " bytes") + " each. Sending them takes about "
                    + Math.round(sendMs) + " of " + Math.round(totalMs) + " ms per request. Sending the answer in one piece, or in larger pieces, avoids that.";
        }
    }

    record Place(String file, int line, String function) {
        static Place of(String text) {
            if (text == null) return null;
            String[] p = text.split("\\|");
            if (p.length != 3 || !p[1].matches("\\d{1,7}")) return null;
            return new Place(p[0], Integer.parseInt(p[1]), p[2]);
        }

        String text() {
            return "`" + function + "` (" + file + " line " + line + ")";
        }
    }

    record Site(Place at, Place caller, boolean template) {}

    /** Calls of repeated queries per request made at one place ({@code site} null: not in the app's own code). */
    record Repeated(Site site, double calls, int queries) {}

    private record Call(String query, Site site) {}

    static CallSites read(Path traces, String method, String route) throws IOException {
        Map<String, Map<Call, Integer>> byTrace = new HashMap<>();
        Map<String, Long> waits = new HashMap<>();
        Map<String, Long> server = new HashMap<>();
        Map<String, Integer> sizes = new HashMap<>();
        Map<Call, Call> same = new HashMap<>();
        Map<String, Sending> sent = new HashMap<>();
        Map<String, long[]> worked = new HashMap<>();
        Map<String, String> processes = new HashMap<>();
        try (BufferedReader r = Files.newBufferedReader(traces, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                JsonNode root;
                try {
                    root = JSON.readTree(line);
                } catch (IOException e) {
                    continue; // counted by TraceFile
                }
                for (JsonNode rs : root.path("resourceSpans")) {
                    for (JsonNode ss : rs.path("scopeSpans")) {
                        for (JsonNode span : ss.path("spans")) read(span, method, route, byTrace, waits, server, sizes, same, sent, worked, processes);
                    }
                }
            }
        }
        long n = server.size();
        if (n == 0) return new CallSites(0, 0, List.of(), false, 0, 0, false, null, null);
        double calls = 0;
        boolean known = false;
        Map<Site, double[]> places = new HashMap<>();
        Map<Site, Set<String>> queries = new HashMap<>();
        for (String trace : server.keySet()) {
            Map<Call, Integer> mine = byTrace.getOrDefault(trace, Map.of());
            Map<String, Integer> perQuery = new HashMap<>();
            for (Map.Entry<Call, Integer> c : mine.entrySet()) {
                calls += c.getValue();
                if (c.getKey().query() == null) continue;
                known = true;
                perQuery.merge(c.getKey().query(), c.getValue(), Integer::sum);
            }
            for (Map.Entry<Call, Integer> c : mine.entrySet()) {
                String q = c.getKey().query();
                if (q == null || perQuery.get(q) < REPEATS) continue;
                places.computeIfAbsent(c.getKey().site(), k -> new double[1])[0] += c.getValue();
                queries.computeIfAbsent(c.getKey().site(), k -> new HashSet<>()).add(q);
            }
        }
        List<Repeated> repeated = new ArrayList<>();
        places.forEach((site, sum) -> repeated.add(new Repeated(site, sum[0] / n, queries.get(site).size())));
        repeated.sort(Comparator.comparingDouble(Repeated::calls).reversed().thenComparing(x -> String.valueOf(x.site())));
        double wait = server.keySet().stream().mapToLong(t -> waits.getOrDefault(t, 0L)).sum() / 1e6 / n;
        double took = server.values().stream().mapToLong(Long::longValue).sum() / 1e6 / n;
        return new CallSites(n, calls / n, List.copyOf(repeated), known, wait, took, server.keySet().stream().anyMatch(waits::containsKey),
                server.keySet().stream().map(sizes::get).filter(java.util.Objects::nonNull).max(Integer::compare).orElse(null),
                average(server.keySet().stream().map(sent::get).filter(java.util.Objects::nonNull).toList()),
                work(server.keySet().stream().map(worked::get).filter(java.util.Objects::nonNull).toList(), n,
                        (int) server.keySet().stream().map(processes::get).filter(java.util.Objects::nonNull).distinct().count()));
    }

    /** Places in what one request said: how often, its calculating, its database time, DevBuddy's time, and the length of its database calls. */
    private static final int SAID = 0, CPU = 1, DATABASE = 2, OWN = 3, SPANS = 4;

    /** Null when no request said how long it calculated. */
    private static Work work(List<long[]> all, long requests, int processes) {
        if (all.stream().noneMatch(w -> w[SAID] > 0)) return null;
        // with database calls but no time of theirs, nobody knows how much of the calculating was the database's
        List<long[]> timed = all.stream().filter(w -> w[SAID] > 0 && (w[SPANS] == 0 || w[DATABASE] > 0)).toList();
        return new Work(timed.size(), timed.isEmpty() ? null : (Double) (timed.stream().mapToLong(w -> w[CPU]).sum() / 1e6 / timed.size()),
                all.stream().mapToLong(w -> w[DATABASE] > 0 ? w[DATABASE] : w[SPANS]).sum() / 1e6 / requests, all.stream().mapToLong(w -> w[OWN]).sum() / 1e6 / requests, processes);
    }

    private static Sending average(List<Sending> all) {
        if (all.isEmpty()) return null;
        return new Sending(all.stream().mapToDouble(Sending::pieces).average().orElse(0), all.stream().mapToDouble(Sending::bytes).average().orElse(0),
                all.stream().mapToDouble(Sending::sendMs).average().orElse(0), all.stream().mapToDouble(Sending::totalMs).average().orElse(0));
    }

    private static double number(String text) {
        return text != null && text.matches("\\d{1,18}") ? Long.parseLong(text) : 0;
    }

    private static void read(JsonNode span, String method, String route, Map<String, Map<Call, Integer>> byTrace,
                             Map<String, Long> waits, Map<String, Long> server, Map<String, Integer> sizes, Map<Call, Call> same, Map<String, Sending> sent,
                             Map<String, long[]> worked, Map<String, String> processes) {
        String trace = span.path("traceId").asText("");
        if (trace.isEmpty()) return;
        Map<String, String> a = new HashMap<>();
        for (JsonNode x : span.path("attributes")) a.put(x.path("key").asText(""), x.path("value").path("stringValue").asText(""));
        String wait = a.get("devbuddy.pool.ns");
        if (wait != null && wait.matches("\\d{1,18}")) waits.merge(trace, Long.parseLong(wait), Long::sum);
        String size = a.get("devbuddy.pool.size");
        if (size != null && size.matches("\\d{1,6}")) sizes.put(trace, Integer.valueOf(size));
        if (number(a.get("devbuddy.sent.pieces")) > 0) {
            sent.put(trace, new Sending(number(a.get("devbuddy.sent.pieces")), number(a.get("devbuddy.sent.bytes")),
                    number(a.get("devbuddy.sent.ns")) / 1e6, number(a.get("devbuddy.sent.total.ns")) / 1e6));
        }
        String cpu = a.get("devbuddy.cpu.ns");
        if (cpu != null && cpu.matches("\\d{1,18}")) {
            long[] w = worked.computeIfAbsent(trace, k -> new long[5]);
            w[SAID]++;
            w[CPU] += Long.parseLong(cpu);
            w[DATABASE] += (long) number(a.get("devbuddy.db.ns"));
            w[OWN] += (long) number(a.get("devbuddy.own.ns"));
            if (a.get("devbuddy.process") != null) processes.put(trace, a.get("devbuddy.process"));
        }
        int kind = span.path("kind").asInt();
        if (kind == 3 && a.containsKey("db.system.name")) {
            Place at = Place.of(a.get("devbuddy.site"));
            Call c = new Call(a.get("devbuddy.query"), at == null ? null
                    : new Site(at, Place.of(a.get("devbuddy.caller")), a.containsKey("devbuddy.template")));
            Call known = same.putIfAbsent(c, c);
            byTrace.computeIfAbsent(trace, k -> new HashMap<>()).merge(known == null ? c : known, 1, Integer::sum);
            worked.computeIfAbsent(trace, k -> new long[5])[SPANS] += Math.max(0, span.path("endTimeUnixNano").asLong() - span.path("startTimeUnixNano").asLong());
        } else if (kind == 2 && method.equalsIgnoreCase(a.get("http.request.method"))
                && route.equals(a.getOrDefault("http.route", a.get("url.path")))) {
            server.put(trace, Math.max(0, span.path("endTimeUnixNano").asLong() - span.path("startTimeUnixNano").asLong()));
        }
    }

    private double repeatedCalls() {
        return repeated.stream().mapToDouble(Repeated::calls).sum();
    }

    private boolean nPlusOne() {
        return repeatedCalls() > Findings.MANY_CALLS;
    }

    /** Many calls, but the queries are different ones. */
    boolean manyDifferent() {
        return known && calls > Findings.MANY_CALLS && !nPlusOne();
    }

    private boolean waits() {
        return waitMeasured && waitMs >= MIN_WAIT_MS && serverMs > 0 && waitMs / serverMs > Thresholds.POOL_WAIT_SHARE;
    }

    /** The rules' findings with the repeated queries and the wait put in; {@code runId}: the run they came from. */
    List<Finding> refine(List<Finding> found, String runId) {
        List<Finding> out = new ArrayList<>();
        for (Finding f : found) {
            if (f.kind().equals(Findings.MANY_DB_CALLS) && known) {
                if (!nPlusOne()) continue;
                Map<String, Double> n = new LinkedHashMap<>(f.numbers());
                n.put("repeatedCallsPerRequest", repeatedCalls());
                out.add(new Finding(f.kind(), f.role(), repeatedText(), f.evidence(), n));
            } else if (f.kind().equals(Findings.UNEXPLAINED_TIME) && waitMeasured && serverMs > 0) {
                // the wait is explained now
                double left = f.numbers().getOrDefault("unmatchedShare", 0.0) - Math.min(1, waitMs / serverMs);
                if (left <= Findings.UNEXPLAINED_SHARE) continue;
                out.add(new Finding(f.kind(), f.role(), "DevBuddy can't see where " + Math.round(left * 100) + "% of the time goes.",
                        f.evidence(), Map.of("unmatchedShare", left)));
            } else {
                out.add(f);
            }
        }
        if (waits()) {
            int at = (int) out.stream().filter(Finding::isPossibleCause).count();
            out.add(at, new Finding(Findings.POOL_WAIT, Finding.SYMPTOM, "Requests wait for a free database connection: about " + ms(waitMs)
                    + " of " + ms(serverMs) + " per request (" + Math.round(Math.min(1, waitMs / serverMs) * 100) + "%). This shows that all connections "
                    + "are busy, not why: a small pool, or requests that hold a connection for long.",
                    List.of(new Finding.Evidence(runId, "poolWaitMs", null)), Map.of("poolWaitMs", waitMs, "serverMs", serverMs)));
        }
        if (sending != null && sending.slow()) {
            int at = sending.most() ? 0 : (int) out.stream().filter(Finding::isPossibleCause).count();
            out.add(at, new Finding(Findings.SMALL_PIECES, Finding.POSSIBLE_CAUSE, sending.text(), List.of(new Finding.Evidence(runId, "sendMs", null)),
                    Map.of("piecesPerAnswer", sending.pieces(), "bytesPerPiece", sending.bytes() / sending.pieces(), "sendMs", sending.sendMs(), "requestMs", sending.totalMs())));
        }
        return out;
    }

    /** The repeated queries and their place in words; null when there is no N+1 pattern. */
    String repeatedCause() {
        return known && nPlusOne() ? repeatedText() : null;
    }

    private String repeatedText() {
        long all = Math.round(calls);
        long rep = Math.min(all, Math.round(repeatedCalls()));
        int queries = repeated.stream().mapToInt(Repeated::queries).max().orElse(1);
        StringBuilder s = new StringBuilder(rep == all ? "All " : rep + " of ").append(all).append(" database calls per request ")
                .append(repeated.size() == 1 && queries == 1 ? "are the same query" : "are a few queries repeated many times")
                .append(": possible N+1 pattern (one database call per record).");
        List<Repeated> known = repeated.stream().filter(r -> r.site() != null).toList();
        if (known.isEmpty()) return s.append(" DevBuddy couldn't find the line of your code that makes them.").toString();
        if (known.size() == 1 && repeated.size() == 1) {
            s.append(known.get(0).site().template() ? " A template triggers them; your nearest code is " : " They are made in ").append(place(known.get(0).site())).append('.');
        } else {
            s.append(" Most are made in: ").append(String.join("; ", known.stream().limit(SHOWN)
                    .map(r -> place(r.site()) + (r.site().template() ? ", by its template" : "") + ", " + Math.max(1, Math.round(r.calls())) + " calls").toList())).append('.');
        }
        return s.append(" The best place for a fix can be elsewhere.").toString();
    }

    private static String place(Site s) {
        return s.at().text() + (s.caller() == null ? "" : ", called from " + s.caller().text());
    }

    /** What the page says about the wait, for a page that uses a database. */
    String waitText() {
        if (!known || calls == 0 || waits()) return "";
        if (!waitMeasured) return " Waiting for a database connection: not measured (no connection pool that DevBuddy knows).";
        return waitMs < 1 ? " No waiting for a database connection." : " Waiting for a database connection: about " + ms(waitMs) + " per request.";
    }

    private static String ms(double v) {
        return Math.round(v) + " ms";
    }
}
