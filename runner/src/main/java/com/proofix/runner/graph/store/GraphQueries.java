package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import ai.relatedb.Node;
import ai.relatedb.Path;
import ai.relatedb.Relationship;
import ai.relatedb.RelateException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * Deterministic graph questions (no AI) over a graph file opened read-only. Every answer is one
 * shortest path HANDLED_BY, then CALLS*0..25, then USES or NEEDS, with every node and edge on it,
 * its evidence, and the weakest certainty on the path. Queries are fixed Cypher with bound
 * parameters: {@code allShortestPaths} over {@code HANDLED_BY|CALLS*1..26}, which stops on cycles.
 */
public final class GraphQueries {
    private GraphQueries() {}

    public static final int MAX_ANSWERS = 1000;
    /** Rows read from one query at most; more means the answer list is truncated. */
    static final int MAX_ROWS = 100_000;
    private static final int PATH_LEN = GraphBuilder.MAX_DEPTH + 1;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A question that cannot be asked as written (unknown question, wrong arguments). */
    public static final class QuestionException extends Exception {
        public QuestionException(String message) {
            super(message);
        }
    }

    private static final String TARGETS_USES = "MATCH (m:Method)-[u:USES]->(t) WHERE (t:Datastore OR t:ExternalService) AND t.kind = $name";
    private static final String TARGETS_NEEDS = "MATCH (m:Method)-[u:NEEDS]->(t:Setting) WHERE t.name = $name";
    private static final String TRACE_ENDPOINT = "MATCH (e:Endpoint) WHERE e.method = $method AND e.path = $path";

    /** One candidate path: endpoint, final target, path elements, and how it ranks. */
    private record Candidate(String endpointKey, String targetKey, Map<String, Object> endpoint, Map<String, Object> target,
                             List<Map<String, Object>> path, int length, Certainty certainty, String sequence) {}

    /** Answers {@code question} with {@code args}. The file must exist; it is never written. */
    public static Map<String, Object> ask(java.nio.file.Path graph, String question, List<String> args)
            throws QuestionException, GraphStore.GraphStoreException {
        String q = question.toLowerCase(Locale.ROOT);
        int want = q.equals("trace") ? 2 : 1;
        if (!List.of("uses", "needs", "impacted-by", "trace").contains(q)) throw new QuestionException("unknown question");
        if (args.size() != want) throw new QuestionException("wrong number of arguments for " + q);
        try {
            RelateNative.ensureVerified();
        } catch (RelateNative.NativeException e) {
            throw new GraphStore.GraphStoreException(e.getMessage());
        }
        if (!Files.isRegularFile(graph, LinkOption.NOFOLLOW_LINKS)) {
            throw new GraphStore.GraphStoreException("graph file not found");
        }
        try (Database db = Database.openReadOnly(graph.toString()); Database.Connection c = db.connect()) {
            Map<String, Object> info = info(c);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("question", q);
            out.put("arguments", List.copyOf(args));
            out.put("meaning", meaning(q, args));
            out.put("graph", info);
            boolean[] truncated = {false};
            List<Candidate> candidates = new ArrayList<>();
            switch (q) {
                case "uses" -> candidates.addAll(reach(c, TARGETS_USES, Map.of("name", args.get(0)), truncated));
                case "needs" -> candidates.addAll(reach(c, TARGETS_NEEDS, Map.of("name", args.get(0)), truncated));
                case "impacted-by" -> {
                    candidates.addAll(reach(c, TARGETS_USES, Map.of("name", args.get(0)), truncated));
                    candidates.addAll(reach(c, TARGETS_NEEDS, Map.of("name", args.get(0)), truncated));
                }
                default -> candidates.addAll(trace(c, args.get(0).toUpperCase(Locale.ROOT), args.get(1), truncated));
            }
            List<Candidate> best = best(candidates);
            if (best.size() > MAX_ANSWERS) {
                best = best.subList(0, MAX_ANSWERS);
                truncated[0] = true;
            }
            List<Map<String, Object>> answers = new ArrayList<>();
            for (Candidate cand : best) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("endpoint", cand.endpoint());
                a.put("target", cand.target());
                a.put("certainty", cand.certainty().name());
                a.put("length", cand.length());
                a.put("path", cand.path());
                answers.add(a);
            }
            out.put("answers", answers);
            out.put("truncated", truncated[0]);
            List<String> deep = deepEndpoints(c);
            out.put("depthLimit", GraphBuilder.MAX_DEPTH);
            out.put("depthLimitReached", !deep.isEmpty());
            out.put("depthLimitedEndpoints", deep);
            return out;
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    private static String meaning(String q, List<String> args) {
        return switch (q) {
            case "uses" -> "endpoints whose handler reaches a Datastore or ExternalService of kind " + args.get(0);
            case "needs" -> "endpoints whose handler reaches a method that needs setting " + args.get(0);
            case "impacted-by" -> "endpoints that may break if " + args.get(0) + " fails or is missing";
            default -> "everything reachable from " + args.get(0).toUpperCase(Locale.ROOT) + " " + args.get(1);
        };
    }

    static Map<String, Object> info(Database.Connection c) throws GraphStore.GraphStoreException {
        List<List<Object>> rows = c.query("MATCH (i:GraphInfo) RETURN i.storeVersion, i.complete, i.unresolvedCalls").rows();
        if (rows.size() != 1 || !Long.valueOf(GraphStore.STORE_VERSION).equals(rows.get(0).get(0))) {
            throw new GraphStore.GraphStoreException("not a DevBuddy graph of a supported version");
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("complete", rows.get(0).get(1));
        info.put("unresolvedCalls", rows.get(0).get(2));
        return info;
    }

    /** Endpoints to targets matched by {@code targetMatch} (binds m, u, t). */
    private static List<Candidate> reach(Database.Connection c, String targetMatch, Map<String, Object> params,
                                         boolean[] truncated) {
        String cypher = targetMatch + " MATCH (e:Endpoint) MATCH p = allShortestPaths((e)-[:HANDLED_BY|CALLS*1.."
                + PATH_LEN + "]->(m)) RETURN e, p, u, t LIMIT " + (MAX_ROWS + 1);
        List<List<Object>> rows = c.query(cypher, params).rows();
        if (rows.size() > MAX_ROWS) {
            truncated[0] = true;
            rows = rows.subList(0, MAX_ROWS);
        }
        List<Candidate> out = new ArrayList<>();
        for (List<Object> row : rows) {
            out.add(candidate((Node) row.get(0), (Path) row.get(1), (Relationship) row.get(2), (Node) row.get(3)));
        }
        return out;
    }

    /** Every method, store, service and setting reachable from the endpoint(s) with that method and path. */
    private static List<Candidate> trace(Database.Connection c, String method, String path, boolean[] truncated) {
        Map<String, Object> params = Map.of("method", method, "path", path);
        String paths = " MATCH p = allShortestPaths((e)-[:HANDLED_BY|CALLS*1.." + PATH_LEN + "]->(m))";
        List<Candidate> out = new ArrayList<>();
        List<List<Object>> methods = c.query(TRACE_ENDPOINT + " MATCH (m:Method)" + paths + " RETURN e, p LIMIT "
                + (MAX_ROWS + 1), params).rows();
        List<List<Object>> targets = c.query(TRACE_ENDPOINT + " MATCH (m:Method)-[u:USES|NEEDS]->(t)" + paths
                + " RETURN e, p, u, t LIMIT " + (MAX_ROWS + 1), params).rows();
        if (methods.size() > MAX_ROWS || targets.size() > MAX_ROWS) truncated[0] = true;
        for (List<Object> row : methods.subList(0, Math.min(methods.size(), MAX_ROWS))) {
            out.add(candidate((Node) row.get(0), (Path) row.get(1), null, null));
        }
        for (List<Object> row : targets.subList(0, Math.min(targets.size(), MAX_ROWS))) {
            out.add(candidate((Node) row.get(0), (Path) row.get(1), (Relationship) row.get(2), (Node) row.get(3)));
        }
        return out;
    }

    private static Candidate candidate(Node e, Path p, Relationship last, Node target) {
        List<Map<String, Object>> path = new ArrayList<>();
        Certainty certainty = Certainty.CERTAIN;
        StringBuilder seq = new StringBuilder();
        Node lastNode = null;
        for (Object el : p.elements()) {
            if (el instanceof Node n) {
                path.add(Map.of("node", node(n)));
                seq.append(key(n)).append('\u0001');
                lastNode = n;
            } else if (el instanceof Relationship r) {
                path.add(Map.of("edge", edge(r, p)));
                certainty = weaker(certainty, r);
            }
        }
        int length = p.elements().size() / 2;
        Node end = lastNode;
        if (last != null) {
            path.add(Map.of("edge", edge(last, p, lastNode, target)));
            path.add(Map.of("node", node(target)));
            certainty = weaker(certainty, last);
            seq.append(key(target));
            length++;
            end = target;
        }
        return new Candidate(key(e), key(end), endpoint(e), node(end), path, length, certainty, seq.toString());
    }

    private static Certainty weaker(Certainty c, Relationship r) {
        Object v = r.properties().get("certainty");
        return v == null ? c : Certainty.weakest(c, Certainty.valueOf((String) v));
    }

    /** Per (endpoint, target): shortest, then strongest weakest-certainty, then node-key order. Sorted. */
    private static List<Candidate> best(List<Candidate> all) {
        Comparator<Candidate> rank = Comparator.comparingInt(Candidate::length)
                .thenComparing(c -> c.certainty() == Certainty.CERTAIN ? 0 : 1)
                .thenComparing(Candidate::sequence);
        Map<String, Candidate> chosen = new TreeMap<>();
        for (Candidate c : all) {
            String k = c.endpointKey() + "\u0000" + c.targetKey();
            Candidate prev = chosen.get(k);
            if (prev == null || rank.compare(c, prev) < 0) chosen.put(k, c);
        }
        List<Candidate> out = new ArrayList<>(chosen.values());
        out.sort(Comparator.<Candidate, String>comparing(c -> (String) c.endpoint().get("path"),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(c -> (String) c.endpoint().get("method"))
                .thenComparing(c -> (String) c.endpoint().get("handler"))
                .thenComparing(Candidate::endpointKey)
                .thenComparing(c -> labelOrder((String) c.target().get("label")))
                .thenComparing(Candidate::targetKey));
        return out;
    }

    private static int labelOrder(String label) {
        int i = List.of(GraphModel.METHOD, GraphModel.DATASTORE, GraphModel.EXTERNAL, GraphModel.SETTING).indexOf(label);
        return i < 0 ? 99 : i;
    }

    private static List<String> deepEndpoints(Database.Connection c) {
        List<String> out = new ArrayList<>();
        for (List<Object> row : c.query("MATCH (e:Endpoint) WHERE e.beyondDepthLimit = true RETURN e.key ORDER BY e.key").rows()) {
            out.add((String) row.get(0));
        }
        return out;
    }

    private static String key(Node n) {
        return (String) n.properties().get("key");
    }

    private static Map<String, Object> endpoint(Node n) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("method", "path", "handler", "status")) m.put(k, n.properties().get(k));
        return m;
    }

    /** A node: label, key, its properties in name order, rule and parsed evidence. */
    private static Map<String, Object> node(Node n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", n.labels().isEmpty() ? null : n.labels().get(0));
        m.put("key", key(n));
        new TreeMap<>(n.properties()).forEach((k, v) -> {
            if (!k.equals("key") && !k.equals("rule") && !k.equals("evidence")) m.put(k, v);
        });
        m.put("rule", n.properties().get("rule"));
        m.put("evidence", evidence(n.properties().get("evidence")));
        return m;
    }

    private static Map<String, Object> edge(Relationship r, Path p) {
        Node from = null;
        Node to = null;
        for (Object el : p.elements()) {
            if (el instanceof Node n) {
                if (n.elementId().equals(r.startElementId())) from = n;
                if (n.elementId().equals(r.endElementId())) to = n;
            }
        }
        return edge(r, p, from, to);
    }

    private static Map<String, Object> edge(Relationship r, Path p, Node from, Node to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", r.type());
        m.put("from", from == null ? null : key(from));
        m.put("to", to == null ? null : key(to));
        m.put("certainty", r.properties().get("certainty"));
        m.put("rule", r.properties().get("rule"));
        m.put("evidence", evidence(r.properties().get("evidence")));
        return m;
    }

    private static JsonNode evidence(Object json) {
        try {
            return json == null ? JSON.createArrayNode() : JSON.readTree((String) json);
        } catch (Exception e) {
            return JSON.createArrayNode();
        }
    }

    // --- small read-only lookups for the chat agent (2B-2a) ---------------------------------

    /**
     * Every endpoint on the map, by path then method: {@code key}, {@code method}, {@code path}
     * (null when unresolved), {@code handler}, {@code status}.
     */
    public static Map<String, Object> pages(java.nio.file.Path graph) throws GraphStore.GraphStoreException {
        try (Database db = openReadOnly(graph); Database.Connection c = db.connect()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("graph", info(c));
            List<Map<String, Object>> pages = new ArrayList<>();
            for (List<Object> row : c.query("MATCH (e:" + GraphModel.ENDPOINT + ") RETURN e").rows()) {
                Map<String, Object> p = ((Node) row.get(0)).properties();
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("key", p.get("key"));
                e.put("method", p.get("method"));
                e.put("path", p.get("path"));
                e.put("handler", p.get("handler"));
                e.put("status", p.get("status"));
                pages.add(e);
            }
            pages.sort(Comparator.comparing((Map<String, Object> e) -> (String) e.get("path"), Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(e -> String.valueOf(e.get("method"))).thenComparing(e -> (String) e.get("key")));
            out.put("pages", pages);
            return out;
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    /**
     * Every connection pool on the map, by key: {@code key}, {@code kind}, {@code maxSize},
     * {@code maxSizeSource}, and the datastores it serves ({@code serves}: kind + certainty).
     */
    public static List<Map<String, Object>> pools(java.nio.file.Path graph) throws GraphStore.GraphStoreException {
        try (Database db = openReadOnly(graph); Database.Connection c = db.connect()) {
            info(c);
            Map<String, Map<String, Object>> pools = new TreeMap<>();
            for (List<Object> row : c.query("MATCH (p:" + GraphModel.CONNECTION_POOL + ") RETURN p").rows()) {
                Map<String, Object> p = ((Node) row.get(0)).properties();
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("key", p.get("key"));
                o.put("kind", p.get("kind"));
                o.put("maxSize", p.get("maxSize"));
                o.put("maxSizeSource", p.get("maxSizeSource"));
                o.put("serves", new ArrayList<Map<String, Object>>());
                pools.put((String) p.get("key"), o);
            }
            for (List<Object> row : c.query("MATCH (p:" + GraphModel.CONNECTION_POOL + ")-[x:" + GraphModel.POOLS + "]->(d:"
                    + GraphModel.DATASTORE + ") RETURN p.key, d.kind, x.certainty ORDER BY d.kind").rows()) {
                Map<String, Object> o = pools.get((String) row.get(0));
                if (o == null) continue;
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("kind", row.get(1));
                d.put("certainty", row.get(2));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> serves = (List<Map<String, Object>>) o.get("serves");
                serves.add(d);
            }
            return List.copyOf(pools.values());
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    /** Which of {@code keys} are node keys on the map (code nodes; Run nodes have ids, not keys). */
    public static java.util.Set<String> existingKeys(java.nio.file.Path graph, java.util.Collection<String> keys)
            throws GraphStore.GraphStoreException {
        java.util.Set<String> found = new java.util.TreeSet<>();
        if (keys.isEmpty()) return found;
        try (Database db = openReadOnly(graph); Database.Connection c = db.connect()) {
            info(c);
            for (List<Object> row : c.query("MATCH (n) WHERE n.key IN $keys RETURN DISTINCT n.key",
                    Map.of("keys", List.copyOf(new java.util.TreeSet<>(keys)))).rows()) {
                if (row.get(0) instanceof String k) found.add(k);
            }
            return found;
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    private static Database openReadOnly(java.nio.file.Path graph) throws GraphStore.GraphStoreException {
        try {
            RelateNative.ensureVerified();
        } catch (RelateNative.NativeException e) {
            throw new GraphStore.GraphStoreException(e.getMessage());
        }
        if (!Files.isRegularFile(graph, LinkOption.NOFOLLOW_LINKS)) throw new GraphStore.GraphStoreException("graph file not found");
        return Database.openReadOnly(graph.toString());
    }
}
