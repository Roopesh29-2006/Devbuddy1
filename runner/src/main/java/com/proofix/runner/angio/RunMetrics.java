package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.SpanMatcher.Match;
import com.proofix.runner.angio.SpanMatcher.Span;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Where a run's server time goes, per graph node (pure logic plus one trace-file reader).
 *
 * <p>Per trace: the tree is rooted at the endpoint's SERVER span that started inside the run's
 * window (traces without one belong to other traffic and are ignored). Every span in the tree
 * gets <b>total</b> = its duration and <b>self</b> = its duration minus the merged time of its
 * direct children (clipped to the span, so overlapping async children never push it below 0).
 * Spans of the trace that are not reachable from the root (missing or foreign parent) are
 * <b>orphans</b> and count as unmatched.
 *
 * <p>Per node: calls, total and self time are summed and later divided by the traced requests;
 * {@code selfShare} = self time / the roots' server time. The endpoint's own self time (the
 * request outside every child span) is kept apart; unmatched self time is kept by span KIND.
 * In a sequential trace endpoint + nodes + unmatched shares add up to 100%.
 */
public final class RunMetrics {
    private RunMetrics() {}

    /** Traces with a root tracked at most (memory bound, as TraceFile). */
    static final int MAX_TRACES = TraceFile.MAX_TRACES;
    /** Spans kept at most across the run; more are counted as untracked. */
    static final int MAX_SPANS = 20_000_000;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Sums for one matched node. {@code byName}: an overload match was involved. */
    public record NodeStat(String key, SpanMatcher.Target target, long spans, long totalNanos, long selfNanos, boolean byName) {}

    /**
     * @param tracedRequests   root SERVER spans of the endpoint in the window
     * @param serverNanos      their summed duration (the share denominator)
     * @param endpointSelfNanos the endpoint spans' own self time
     * @param nodes            matched Method and Datastore nodes, by key
     * @param unmatchedSelfNanosByKind unmatched self time by span kind name
     * @param unmatchedSpansByKind     unmatched span counts by span kind name
     * @param orphanSpans      spans not reachable from the root (included in the unmatched numbers)
     * @param badLines         lines that were not OTLP JSON
     * @param untrackedSpans   spans skipped because a memory bound was reached
     */
    public record Result(long tracedRequests, long serverNanos, long endpointSelfNanos, Map<String, NodeStat> nodes,
                         Map<String, Long> unmatchedSelfNanosByKind, Map<String, Long> unmatchedSpansByKind,
                         long orphanSpans, long badLines, long untrackedSpans) {
        public double share(long nanos) {
            return serverNanos == 0 ? 0 : (double) nanos / serverNanos;
        }

        public long unmatchedSelfNanos() {
            return unmatchedSelfNanosByKind.values().stream().mapToLong(Long::longValue).sum();
        }
    }

    /** Reads a run's trace file (two passes: roots first, then only their traces' spans). */
    public static Result measure(Path file, SpanMatcher.Catalog catalog, long sinceEpochNanos) throws AngioException {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new AngioException("trace file not found");
            if (Files.size(file) > TraceFile.MAX_FILE_BYTES) throw new AngioException("trace file is larger than 8 GB");
        } catch (IOException e) {
            throw new AngioException("trace file could not be read");
        }
        String method = catalog.endpoint().method();
        String path = catalog.endpoint().path();
        Set<String> rootTraces = new HashSet<>();
        long[] bad = {0};
        long[] untracked = {0};
        forEachSpan(file, bad, s -> {
            if (s.traceId() != null && s.kind() == SpanMatcher.KIND_SERVER && s.startNanos() >= sinceEpochNanos
                    && SpanMatcher.isEndpoint(s, method, path)) {
                if (rootTraces.size() < MAX_TRACES || rootTraces.contains(s.traceId())) rootTraces.add(s.traceId());
                else untracked[0]++;
            }
        });
        List<Span> kept = new ArrayList<>();
        long[] ignoredBad = {0};
        forEachSpan(file, ignoredBad, s -> {
            if (s.traceId() == null || !rootTraces.contains(s.traceId())) return;
            if (kept.size() >= MAX_SPANS) untracked[0]++;
            else kept.add(s);
        });
        Result r = compute(kept, catalog, sinceEpochNanos);
        return new Result(r.tracedRequests(), r.serverNanos(), r.endpointSelfNanos(), r.nodes(), r.unmatchedSelfNanosByKind(),
                r.unmatchedSpansByKind(), r.orphanSpans(), bad[0], untracked[0]);
    }

    private static void forEachSpan(Path file, long[] bad, Consumer<Span> each) throws AngioException {
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode root;
                try {
                    root = JSON.readTree(line);
                } catch (IOException e) {
                    bad[0]++;
                    continue;
                }
                List<JsonNode> resources = new ArrayList<>();
                if (root.has("resourceSpans")) root.get("resourceSpans").forEach(resources::add);
                else if (root.has("scopeSpans")) resources.add(root);
                else {
                    bad[0]++;
                    continue;
                }
                for (JsonNode rs : resources) {
                    for (JsonNode ss : rs.path("scopeSpans")) {
                        for (JsonNode span : ss.path("spans")) each.accept(SpanMatcher.read(span));
                    }
                }
            }
        } catch (IOException e) {
            throw new AngioException("trace file could not be read");
        }
    }

    /** The metrics of already-read spans (any order, any mix of traces). */
    public static Result compute(List<Span> spans, SpanMatcher.Catalog catalog, long sinceEpochNanos) {
        SpanMatcher.Matcher matcher = new SpanMatcher.Matcher(catalog);
        String method = catalog.endpoint().method();
        String path = catalog.endpoint().path();
        Map<String, List<Span>> byTrace = new LinkedHashMap<>();
        for (Span s : spans) {
            if (s.traceId() != null) byTrace.computeIfAbsent(s.traceId(), k -> new ArrayList<>()).add(s);
        }
        Acc acc = new Acc();
        for (List<Span> trace : byTrace.values()) {
            Span root = null;
            for (Span s : trace) {
                if (s.kind() == SpanMatcher.KIND_SERVER && s.startNanos() >= sinceEpochNanos && SpanMatcher.isEndpoint(s, method, path)
                        && (root == null || s.startNanos() < root.startNanos())) {
                    root = s;
                }
            }
            if (root == null) continue;
            acc.requests++;
            acc.server += root.durationNanos();
            tree(trace, root, matcher, acc);
        }
        Map<String, NodeStat> nodes = new TreeMap<>();
        acc.nodes.forEach((k, a) -> nodes.put(k, new NodeStat(k, a.target, a.spans, a.total, a.self, a.byName)));
        return new Result(acc.requests, acc.server, acc.endpointSelf, Collections.unmodifiableMap(nodes),
                Collections.unmodifiableMap(new TreeMap<>(acc.unmatchedSelf)),
                Collections.unmodifiableMap(new TreeMap<>(acc.unmatchedSpans)), acc.orphans, 0, 0);
    }

    private static final class NodeAcc {
        SpanMatcher.Target target;
        long spans;
        long total;
        long self;
        boolean byName;
    }

    private static final class Acc {
        long requests;
        long server;
        long endpointSelf;
        long orphans;
        final Map<String, NodeAcc> nodes = new HashMap<>();
        final Map<String, Long> unmatchedSelf = new HashMap<>();
        final Map<String, Long> unmatchedSpans = new HashMap<>();
    }

    private static void tree(List<Span> trace, Span root, SpanMatcher.Matcher matcher, Acc acc) {
        Map<String, List<Span>> children = new HashMap<>();
        for (Span s : trace) {
            if (s != root && s.parentId() != null) children.computeIfAbsent(s.parentId(), k -> new ArrayList<>()).add(s);
        }
        Set<Span> reached = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Set<String> seenIds = new HashSet<>();
        Deque<Span> todo = new ArrayDeque<>();
        todo.push(root);
        while (!todo.isEmpty()) {
            Span s = todo.pop();
            if (!reached.add(s)) continue;
            List<Span> kids = s.spanId() != null && seenIds.add(s.spanId()) ? children.getOrDefault(s.spanId(), List.of()) : List.of();
            add(s, selfNanos(s, kids), matcher.match(s), acc, s == root);
            for (Span k : kids) todo.push(k);
        }
        for (Span s : trace) {
            if (reached.contains(s)) continue;
            acc.orphans++;
            List<Span> kids = s.spanId() == null ? List.of() : children.getOrDefault(s.spanId(), List.of());
            unmatched(SpanMatcher.kindName(s.kind()), selfNanos(s, kids), acc);
        }
    }

    private static void add(Span s, long self, Match m, Acc acc, boolean isRoot) {
        switch (m.target()) {
            case ENDPOINT -> acc.endpointSelf += self;
            case METHOD, DATASTORE, POOL -> {
                NodeAcc a = acc.nodes.computeIfAbsent(m.key(), k -> new NodeAcc());
                a.target = m.target();
                a.spans++;
                a.total += s.durationNanos();
                a.self += self;
                a.byName |= m.byName();
            }
            default -> unmatched(m.unmatchedKind(), self, acc);
        }
    }

    private static void unmatched(String kind, long self, Acc acc) {
        acc.unmatchedSelf.merge(kind, self, Long::sum);
        acc.unmatchedSpans.merge(kind, 1L, Long::sum);
    }

    /** Duration minus the union of the children's intervals clipped to the span; never below 0. */
    static long selfNanos(Span s, List<Span> children) {
        long start = s.startNanos();
        long end = Math.max(start, s.endNanos());
        if (children.isEmpty()) return end - start;
        List<long[]> iv = new ArrayList<>();
        for (Span c : children) {
            long a = Math.max(start, c.startNanos());
            long b = Math.min(end, c.endNanos());
            if (b > a) iv.add(new long[] {a, b});
        }
        iv.sort((x, y) -> Long.compare(x[0], y[0]));
        long covered = 0;
        long curA = -1;
        long curB = -1;
        boolean open = false;
        for (long[] x : iv) {
            if (!open || x[0] > curB) {
                if (open) covered += curB - curA;
                curA = x[0];
                curB = x[1];
                open = true;
            } else {
                curB = Math.max(curB, x[1]);
            }
        }
        if (open) covered += curB - curA;
        return Math.max(0, (end - start) - covered);
    }
}
