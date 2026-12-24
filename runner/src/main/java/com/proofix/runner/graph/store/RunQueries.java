package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import ai.relatedb.Node;
import ai.relatedb.Path;
import ai.relatedb.Relationship;
import ai.relatedb.RelateException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.PlainSummary;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphBuilder;
import com.proofix.runner.graph.GraphModel;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Read-only questions about mapped runs ({@code ask <g> runs}, {@code ask <g> hotspots}). Every
 * number in an answer and in its plain-English summary is a stored Run property or edge property;
 * nothing is recomputed from traces or estimated. Graphs without runs answer with empty lists.
 */
public final class RunQueries {
    private RunQueries() {}

    /** Hotspot lines in the summary at most (the JSON has all of them). */
    public static final int TOP = 10;
    private static final int PATH_LEN = GraphBuilder.MAX_DEPTH + 1;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Datastore kind -> name in sentences. */
    static final Map<String, String> DISPLAY = Map.of("POSTGRESQL", "Postgres", "H2", "H2", "MYSQL", "MySQL",
            "MARIADB", "MariaDB", "MONGODB", "MongoDB", "REDIS", "Redis", "SQLITE", "SQLite");

    /** Every mapped run, oldest first: id, kind, endpoint, users, avgMs, p95Ms, tracedRequests. */
    public static Map<String, Object> runs(java.nio.file.Path graph) throws GraphStore.GraphStoreException {
        try (Database db = open(graph); Database.Connection c = db.connect()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("question", "runs");
            out.put("graph", GraphQueries.info(c));
            List<Map<String, Object>> runs = new ArrayList<>();
            for (List<Object> row : c.query("MATCH (r:" + RunStore.RUN + ")-[:" + RunStore.RAN_AGAINST + "]->(e:Endpoint) "
                    + "RETURN r, e.method, e.path").rows()) {
                Map<String, Object> p = ((Node) row.get(0)).properties();
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("id", p.get("id"));
                r.put("kind", p.get("kind"));
                r.put("endpoint", row.get(1) + " " + row.get(2));
                r.put("startedAt", p.get("startedAt"));
                r.put("users", p.get("users"));
                r.put("avgMs", p.get("avgMs"));
                r.put("p95Ms", p.get("p95Ms"));
                r.put("tracedRequests", p.get("tracedRequests"));
                r.put("rateLimited", p.get("rateLimited"));
                r.put("poolSize", p.get("poolSize"));
                r.put("poolSizeSource", p.get("poolSizeSource") == null ? "unknown" : p.get("poolSizeSource"));
                runs.add(r);
            }
            runs.sort(Comparator.comparing((Map<String, Object> r) -> (String) r.get("startedAt"))
                    .thenComparing(r -> (String) r.get("id")));
            out.put("runs", runs);
            out.put("summary", runsText(runs));
            return out;
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    static String runsText(List<Map<String, Object>> runs) {
        if (runs.isEmpty()) return "No measured runs on this graph yet (angio measure, then angio map).";
        StringBuilder s = new StringBuilder(runs.size() == 1 ? "1 measured run:\n" : runs.size() + " measured runs:\n");
        for (Map<String, Object> r : runs) {
            s.append("  ").append(r.get("id")).append("  ").append(r.get("kind")).append("  ").append(r.get("endpoint"))
                    .append("  ").append(r.get("users")).append(" users, avg ").append(ms(r.get("avgMs")))
                    .append(", slowest 5% ").append(ms(r.get("p95Ms"))).append(", ").append(r.get("tracedRequests"))
                    .append(" sampled requests");
            if (r.get("poolSize") != null) s.append(", pool ").append(r.get("poolSize")).append(" (set at start)");
            if (r.get("rateLimited") instanceof Number n && n.longValue() > 0) s.append(", ").append(n).append(" rate-limited");
            s.append('\n');
        }
        return s.toString().stripTrailing();
    }

    /**
     * Where the endpoint's time went in one run: {@code run} is a run id, "latest" or null
     * (latest). With no run for the endpoint the answer has {@code run: null}.
     */
    public static Map<String, Object> hotspots(java.nio.file.Path graph, String method, String path, String run)
            throws GraphStore.GraphStoreException, GraphQueries.QuestionException {
        String m = method.toUpperCase(Locale.ROOT);
        try (Database db = open(graph); Database.Connection c = db.connect()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("question", "hotspots");
            out.put("endpoint", m + " " + path);
            out.put("graph", GraphQueries.info(c));
            Map<String, Object> ep = Map.of("method", m, "path", path);
            if (c.query("MATCH (e:Endpoint) WHERE e.method = $method AND e.path = $path RETURN e.key", ep).rows().isEmpty()) {
                throw new GraphQueries.QuestionException("endpoint " + m + " " + path + " is not in the graph");
            }
            List<Map<String, Object>> mapStores = mapDatastores(c, ep);
            out.put("mapDatastores", mapStores);

            List<Map<String, Object>> candidates = new ArrayList<>();
            for (List<Object> row : c.query("MATCH (r:" + RunStore.RUN + ")-[x:" + RunStore.RAN_AGAINST + "]->(e:Endpoint) "
                    + "WHERE e.method = $method AND e.path = $path RETURN r, x", ep).rows()) {
                Map<String, Object> props = new TreeMap<>(((Node) row.get(0)).properties());
                Map<String, Object> x = ((Relationship) row.get(1)).properties();
                props.put("__endpointSelfMsPerRequest", x.get("selfMsPerRequest"));
                props.put("__endpointSelfShare", x.get("selfShare"));
                candidates.add(props);
            }
            candidates.sort(Comparator.comparing((Map<String, Object> r) -> (String) r.get("startedAt"))
                    .thenComparing(r -> (String) r.get("id")));
            Map<String, Object> chosen = null;
            if (run == null || run.equals("latest")) {
                if (!candidates.isEmpty()) chosen = candidates.get(candidates.size() - 1);
            } else {
                for (Map<String, Object> r : candidates) if (run.equals(r.get("id"))) chosen = r;
                if (chosen == null) throw new GraphQueries.QuestionException("no run " + run + " for " + m + " " + path);
            }
            if (chosen == null) {
                out.put("run", null);
                out.put("hotspots", List.of());
                out.put("summary", "No measured runs for " + m + " " + path + " yet (angio measure, then angio map).");
                return out;
            }
            String id = (String) chosen.get("id");
            Map<String, Object> runOut = new LinkedHashMap<>();
            for (String k : List.of("id", "kind", "users", "durationSeconds", "startedAt", "sampleRatio", "tracedRequests",
                    "requests", "avgMs", "p95Ms", "errors", "rateLimited", "agentVersion", "unmatchedShare", "poolSize")) {
                runOut.put(k, chosen.get(k));
            }
            runOut.put("poolSizeSource", chosen.get("poolSizeSource") == null ? "unknown" : chosen.get("poolSizeSource"));
            runOut.put("unmatchedByKind", parse((String) chosen.get("unmatchedByKind")));
            out.put("run", runOut);
            Map<String, Object> endpointSelf = new LinkedHashMap<>();
            endpointSelf.put("selfMsPerRequest", chosen.get("__endpointSelfMsPerRequest"));
            endpointSelf.put("selfShare", chosen.get("__endpointSelfShare"));
            out.put("endpointSelf", endpointSelf);

            Map<String, Object> rid = Map.of("id", id);
            List<Map<String, Object>> observed = new ArrayList<>();
            for (List<Object> row : c.query("MATCH (r:" + RunStore.RUN + ")-[x:" + RunStore.OBSERVED_DATASTORE + "]->(d:Datastore) "
                    + "WHERE r.id = $id RETURN x, d.key, d.kind", rid).rows()) {
                Map<String, Object> x = ((Relationship) row.get(0)).properties();
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("label", "Datastore");
                h.put("key", row.get(1));
                h.put("kind", row.get(2));
                h.put("callsPerRequest", x.get("callsPerRequest"));
                h.put("selfMsPerRequest", x.get("selfMsPerRequest"));
                h.put("selfShare", x.get("selfShare"));
                observed.add(h);
            }
            List<String> observedKinds = observed.stream().map(h -> (String) h.get("kind")).sorted().toList();
            Map<String, List<String>> usesByMethod = new TreeMap<>();
            for (List<Object> row : c.query("MATCH (r:" + RunStore.RUN + ")-[:" + RunStore.MEASURED + "]->(m:Method)-[:USES]->(d:Datastore) "
                    + "WHERE r.id = $id RETURN DISTINCT m.key, d.kind", rid).rows()) {
                usesByMethod.computeIfAbsent((String) row.get(0), k -> new ArrayList<>()).add((String) row.get(1));
            }
            List<Map<String, Object>> hot = new ArrayList<>(observed);
            for (List<Object> row : c.query("MATCH (r:" + RunStore.RUN + ")-[x:" + RunStore.MEASURED + "]->(m:Method) "
                    + "WHERE r.id = $id RETURN x, m.key, m.class, m.name", rid).rows()) {
                Map<String, Object> x = ((Relationship) row.get(0)).properties();
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("label", "Method");
                h.put("key", row.get(1));
                h.put("class", row.get(2));
                h.put("name", row.get(3));
                for (String k : List.of("callsPerRequest", "totalMsPerRequest", "selfMsPerRequest", "selfShare", "spanCount", "match")) {
                    h.put(k, x.get(k));
                }
                List<Map<String, Object>> stores = new ArrayList<>();
                for (String kind : usesByMethod.getOrDefault((String) row.get(1), List.of()).stream().sorted().toList()) {
                    stores.add(ordered("kind", kind, "observedInRun", observedKinds.contains(kind)));
                }
                h.put("uses", stores);
                hot.add(h);
            }
            for (List<Object> row : c.query("MATCH (r:" + RunStore.RUN + ")-[x:" + RunStore.MEASURED_POOL + "]->(p:"
                    + GraphModel.CONNECTION_POOL + ") WHERE r.id = $id RETURN x, p", rid).rows()) {
                Map<String, Object> x = ((Relationship) row.get(0)).properties();
                Map<String, Object> p = ((Node) row.get(1)).properties();
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("label", GraphModel.CONNECTION_POOL);
                h.put("key", p.get("key"));
                h.put("kind", p.get("kind"));
                h.put("maxSize", p.get("maxSize"));
                h.put("maxSizeSource", p.get("maxSizeSource"));
                h.put("maxSizeByProfile", p.get("maxSizeByProfile"));
                for (String k : List.of("callsPerRequest", "totalMsPerRequest", "selfMsPerRequest", "selfShare", "spanCount")) {
                    h.put(k, x.get(k));
                }
                hot.add(h);
            }
            hot.sort(Comparator.comparing((Map<String, Object> h) -> -num(h.get("selfShare"))).thenComparing(h -> (String) h.get("key")));
            out.put("hotspots", hot);
            out.put("observedDatastores", observedKinds);
            out.put("summary", hotspotsText(path, runOut, endpointSelf, hot, mapStores, observedKinds));
            return out;
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    /** Datastores the map reaches from the endpoint, each with its strongest path certainty. */
    private static List<Map<String, Object>> mapDatastores(Database.Connection c, Map<String, Object> ep) {
        Map<String, Certainty> best = new TreeMap<>();
        for (List<Object> row : c.query("MATCH (m:Method)-[u:USES]->(d:Datastore) MATCH (e:Endpoint) WHERE e.method = $method "
                + "AND e.path = $path MATCH p = allShortestPaths((e)-[:HANDLED_BY|CALLS*1.." + PATH_LEN + "]->(m)) "
                + "RETURN d.kind, u, p LIMIT " + GraphQueries.MAX_ROWS, ep).rows()) {
            Certainty cert = certainty((Relationship) row.get(1), Certainty.CERTAIN);
            for (Object el : ((Path) row.get(2)).elements()) {
                if (el instanceof Relationship r) cert = certainty(r, cert);
            }
            best.merge((String) row.get(0), cert, (a, b) -> a == Certainty.CERTAIN || b == Certainty.CERTAIN ? Certainty.CERTAIN : a);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        best.forEach((k, v) -> out.add(ordered("kind", k, "certainty", v.name())));
        return out;
    }

    private static Certainty certainty(Relationship r, Certainty c) {
        Object v = r.properties().get("certainty");
        return v == null ? c : Certainty.weakest(c, Certainty.valueOf((String) v));
    }

    /**
     * The plain-English summary, built only from the stored values passed in, e.g.
     * <pre>
     * Where reports time goes (50 users, Postgres, based on 38 sampled reports):
     *   1. Postgres (database calls): 41 calls per report, 78% of the time
     *   2. LineRepository.findById: 40 calls per report, 9% of the time on its own (6.1 ms per report including what it calls) -> Postgres (observed)
     *   3. The request itself, outside every traced call: 4% of the time
     * Unmatched: 6% (INTERNAL 5%, CLIENT 1%).
     * Database: the map said possibly H2 or POSTGRESQL; this run observed POSTGRESQL.
     * </pre>
     */
    static String hotspotsText(String path, Map<String, Object> run, Map<String, Object> endpointSelf,
                               List<Map<String, Object>> hot, List<Map<String, Object>> mapStores, List<String> observed) {
        String noun = PlainSummary.noun(path);
        String per = noun.equals("the endpoint") ? "request" : noun;
        long n = (long) num(run.get("tracedRequests"));
        StringBuilder s = new StringBuilder("Where ").append(noun.equals("the endpoint") ? "the endpoint's" : noun).append(" time goes (")
                .append((long) num(run.get("users"))).append(" users, ");
        if (!observed.isEmpty()) s.append(String.join(" + ", observed.stream().map(RunQueries::display).toList())).append(", ");
        s.append("based on ").append(n).append(" sampled ").append(n == 1 ? per : plural(per)).append("):\n");
        List<Object[]> lines = new ArrayList<>();
        for (Map<String, Object> h : hot) lines.add(new Object[] {num(h.get("selfShare")), h});
        lines.add(new Object[] {num(endpointSelf.get("selfShare")), null});
        lines.sort(Comparator.comparing((Object[] l) -> -(double) l[0]));
        int i = 0;
        for (Object[] l : lines) {
            if (i >= TOP) break;
            @SuppressWarnings("unchecked")
            Map<String, Object> h = (Map<String, Object>) l[1];
            s.append("  ").append(++i).append(". ");
            if (h == null) {
                s.append("The request itself, outside every traced call: ").append(pct(l[0])).append(" of the time\n");
            } else if (GraphModel.CONNECTION_POOL.equals(h.get("label"))) {
                s.append("Waiting for a database connection (").append(poolSize(h, run)).append("): ")
                        .append(pct(h.get("selfShare"))).append(" of the time (")
                        .append(waits(h.get("callsPerRequest"), per)).append(", ").append(ms(h.get("totalMsPerRequest")))
                        .append(" per ").append(per).append(")\n");
            } else if ("Datastore".equals(h.get("label"))) {
                s.append(display((String) h.get("kind"))).append(" (database calls): ").append(calls(h.get("callsPerRequest"), per))
                        .append(", ").append(pct(h.get("selfShare"))).append(" of the time\n");
            } else {
                String cls = (String) h.get("class");
                s.append(cls.substring(cls.lastIndexOf('.') + 1)).append('.').append(h.get("name")).append(": ")
                        .append(calls(h.get("callsPerRequest"), per)).append(", ").append(pct(h.get("selfShare")))
                        .append(" of the time on its own (").append(ms(h.get("totalMsPerRequest"))).append(" per ").append(per)
                        .append(" including what it calls)");
                if ("by-name".equals(h.get("match"))) s.append(" [matched by name; overloads]");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> uses = (List<Map<String, Object>>) h.get("uses");
                List<String> tags = new ArrayList<>();
                for (Map<String, Object> u : uses) {
                    tags.add(display((String) u.get("kind"))
                            + (Boolean.TRUE.equals(u.get("observedInRun")) ? " (observed)" : " (possible, not seen in this run)"));
                }
                if (!tags.isEmpty()) s.append(" -> ").append(String.join(", ", tags));
                s.append('\n');
            }
        }
        if (lines.size() > TOP) s.append("  (").append(lines.size() - TOP).append(" more in the JSON)\n");
        s.append("Unmatched: ").append(pct(run.get("unmatchedShare")));
        @SuppressWarnings("unchecked")
        Map<String, Object> byKind = (Map<String, Object>) run.get("unmatchedByKind");
        List<String> parts = new ArrayList<>();
        byKind.entrySet().stream().sorted(Comparator.comparing((Map.Entry<String, Object> e) -> -num(e.getValue())))
                .forEach(e -> parts.add(e.getKey() + " " + pct(e.getValue())));
        if (!parts.isEmpty()) s.append(" (by span kind: ").append(String.join(", ", parts)).append(')');
        s.append(".\nDatabase: ");
        List<String> certain = new ArrayList<>();
        List<String> possible = new ArrayList<>();
        for (Map<String, Object> d : mapStores) {
            (Certainty.CERTAIN.name().equals(d.get("certainty")) ? certain : possible).add((String) d.get("kind"));
        }
        if (certain.isEmpty() && possible.isEmpty()) s.append("the map showed no database for this endpoint");
        else {
            s.append("the map said ");
            if (!certain.isEmpty()) s.append(String.join(" and ", certain));
            if (!certain.isEmpty() && !possible.isEmpty()) s.append(", and ");
            if (!possible.isEmpty()) s.append("possibly ").append(String.join(" or ", possible));
        }
        s.append("; this run ").append(observed.isEmpty() ? "observed no database calls" : "observed " + String.join(" and ", observed))
                .append('.');
        return s.toString();
    }

    /** A two-entry map in this key order (Map.of has no stable order, and the JSON must be deterministic). */
    private static Map<String, Object> ordered(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    /**
     * "pool of 10, default" / "pool of 20, configured" from the graph (the code's own config); when
     * the start script overrode the size: "pool of 50 in this run, set at start; the code's config:
     * 10, default"; when the run's size is not known: "...; size in this run not recorded".
     */
    static String poolSize(Map<String, Object> pool, Map<String, Object> run) {
        String code;
        if (pool.get("maxSize") instanceof Number n) code = n.longValue() + ", " + pool.get("maxSizeSource");
        else code = "size not readable from the config";
        String profiles = pool.get("maxSizeByProfile") instanceof String j && !j.equals("{}") ? "; other profiles: " + profilesText(j) : "";
        Object source = run.get("poolSizeSource");
        if ("start-script override".equals(source) && run.get("poolSize") instanceof Number used) {
            return "pool of " + used.longValue() + " in this run, set at start; the code's config: " + code + profiles;
        }
        String base = pool.get("maxSize") instanceof Number ? "pool of " + code : code;
        return base + profiles + ("not overridden at start".equals(source) ? "" : "; size in this run not recorded");
    }

    /** {"postgres":40,"test":null} -> "postgres 40, test not readable". */
    private static String profilesText(String json) {
        try {
            List<String> parts = new ArrayList<>();
            JSON.readTree(json).fields().forEachRemaining(e -> parts.add(e.getKey() + " "
                    + (e.getValue().isIntegralNumber() ? e.getValue().asText() : "not readable")));
            return String.join(", ", parts);
        } catch (Exception e) {
            return "not readable";
        }
    }

    private static String waits(Object perRequest, String per) {
        String c = calls(perRequest, per);
        return c.replace(" calls per ", " waits per ").replace(" call per ", " wait per ");
    }

    private static String plural(String noun) {
        return noun.endsWith("s") ? noun + "es" : noun + "s";
    }

    private static String display(String kind) {
        return DISPLAY.getOrDefault(kind, kind);
    }

    /** "42 calls per report" (one decimal only when it is not a whole number at that precision). */
    static String calls(Object perRequest, String per) {
        String n = String.format(Locale.ROOT, "%.1f", num(perRequest));
        if (n.endsWith(".0")) n = n.substring(0, n.length() - 2);
        return n + (n.equals("1") ? " call per " : " calls per ") + per;
    }

    static String pct(Object share) {
        double p = 100 * num(share);
        if (p > 0 && p < 0.5) return "<1%";
        return String.format(Locale.ROOT, "%.0f%%", p);
    }

    static String ms(Object ms) {
        double v = num(ms);
        if (v > 0 && v < 0.05) return "<0.1 ms";
        return PlainSummary.time(Math.round(v * 1e6));
    }

    private static double num(Object o) {
        return o instanceof Number x ? x.doubleValue() : 0;
    }

    private static Object parse(String json) {
        try {
            JsonNode n = json == null ? JSON.createObjectNode() : JSON.readTree(json);
            Map<String, Object> m = new TreeMap<>();
            n.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asDouble()));
            return m;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Database open(java.nio.file.Path graph) throws GraphStore.GraphStoreException {
        try {
            RelateNative.ensureVerified();
        } catch (RelateNative.NativeException e) {
            throw new GraphStore.GraphStoreException(e.getMessage());
        }
        if (!Files.isRegularFile(graph, LinkOption.NOFOLLOW_LINKS)) throw new GraphStore.GraphStoreException("graph file not found");
        return Database.openReadOnly(graph.toString());
    }
}
