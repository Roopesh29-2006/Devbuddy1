package com.proofix.agent.ui;

import com.proofix.agent.Thresholds;
import com.proofix.agent.tools.Names;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The flow graph of one page, computed in code for the page to draw (it adds nothing to the numbers):
 * <ul>
 *   <li>{@link #measured}: one finished level, from that run's hotspots (the steps the traces saw, with calls
 *       per request, time per call and share of the request time) and the map's paths of the page (who calls
 *       whom). Nodes: the page, the traced methods, the connection pool, each observed database, and, when the
 *       run has unmatched time, "outside calls" (client spans; the runner never reads which service) and
 *       "not on the map" (these two without edges: their callers and calls are not measured). At most {@link Thresholds#FLOW_MAX_NODES}; the methods with the least time are
 *       grouped as "other steps". Edges: the map's caller to callee, skipping callers the traces did not see.
 *       Dots: rate = the level's requests per second x the callee's calls per request; travel time from the
 *       time per call; one dot = {@code dotScale} calls so that at most {@link Thresholds#FLOW_MAX_DOTS} are
 *       on screen.</li>
 *   <li>{@link #fromMap}: before the first level of a page finishes, the page's path from the map alone:
 *       grey, no dots, no numbers.</li>
 * </ul>
 * Layout: columns by call depth, rows in a stable order (the page keeps a node's place once given).
 */
public final class FlowBuilder {
    private FlowBuilder() {}

    /** The colour band of a share of the request time (the page writes the share in the node too). */
    public static String band(double share) {
        return share > Thresholds.FLOW_BAD_SHARE ? "bad" : share >= Thresholds.FLOW_WARN_SHARE ? "warn" : "neutral";
    }

    /** Seconds a dot takes along an edge: longer calls move slower, within a readable range. */
    public static double travelSeconds(double msPerCall) {
        double t = Thresholds.FLOW_MIN_TRAVEL_S + Math.log10(1 + Math.max(0, msPerCall)) * 0.8;
        return Math.round(Math.max(Thresholds.FLOW_MIN_TRAVEL_S, Math.min(Thresholds.FLOW_MAX_TRAVEL_S, t)) * 100) / 100.0;
    }

    /** The map's edges of the page's paths: {@code from -> to} by type, and every node met, in path order. */
    record MapPaths(Map<String, Set<String>> calls, Map<String, Set<String>> uses, String handler, Map<String, Map<String, Object>> nodes) {}

    @SuppressWarnings("unchecked")
    static MapPaths paths(Map<String, Object> trace) {
        Map<String, Set<String>> calls = new LinkedHashMap<>();
        Map<String, Set<String>> uses = new LinkedHashMap<>();
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        String handler = null;
        if (trace != null && trace.get("answers") instanceof List<?> answers) {
            for (Object a : answers) {
                if (!(a instanceof Map<?, ?> am) || !(am.get("path") instanceof List<?> path)) continue;
                for (Object step : path) {
                    if (!(step instanceof Map<?, ?> s)) continue;
                    if (s.get("node") instanceof Map<?, ?> n && n.get("key") instanceof String k) nodes.putIfAbsent(k, (Map<String, Object>) n);
                    if (s.get("edge") instanceof Map<?, ?> e && e.get("from") instanceof String f && e.get("to") instanceof String t) {
                        String type = String.valueOf(e.get("type"));
                        if (type.equals("HANDLED_BY")) handler = handler == null ? t : handler;
                        else if (type.equals("CALLS")) calls.computeIfAbsent(f, x -> new LinkedHashSet<>()).add(t);
                        else if (type.equals("USES")) uses.computeIfAbsent(f, x -> new LinkedHashSet<>()).add(t);
                    }
                }
            }
        }
        return new MapPaths(calls, uses, handler, nodes);
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }

    private static Map<String, Object> node(String id, String kind, String name, String full) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("kind", kind);
        n.put("name", name);
        n.put("full", full);
        return n;
    }

    private static Map<String, Object> edge(String from, String to) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("from", from);
        e.put("to", to);
        return e;
    }

    /** The page's path from the map, before any level of it is measured: grey, no dots, no numbers. */
    public static Map<String, Object> fromMap(String page, String tag, Map<String, Object> trace) {
        MapPaths p = paths(trace);
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        nodes.add(at(node("page", "page", page, page), 0, 0));
        Map<String, Integer> depth = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        if (p.handler() != null) {
            depth.put(p.handler(), 1);
            queue.add(p.handler());
            edges.add(edge("page", p.handler()));
        }
        int methodsCap = Thresholds.FLOW_MAX_NODES - 1;
        while (!queue.isEmpty() && depth.size() < methodsCap) {
            String m = queue.poll();
            for (String c : p.calls().getOrDefault(m, Set.of())) {
                if (depth.containsKey(c) || depth.size() >= methodsCap) continue;
                depth.put(c, depth.get(m) + 1);
                queue.add(c);
                edges.add(edge(m, c));
            }
        }
        Map<Integer, Integer> rows = new HashMap<>();
        int maxCol = 0;
        for (Map.Entry<String, Integer> d : depth.entrySet()) {
            int col = d.getValue();
            maxCol = Math.max(maxCol, col);
            nodes.add(at(node(d.getKey(), "method", Names.forKey(d.getKey()), full(d.getKey())), col, rows.merge(col, 1, Integer::sum) - 1));
        }
        Set<String> stores = new LinkedHashSet<>();
        for (String m : depth.keySet()) {
            for (String s : p.uses().getOrDefault(m, Set.of())) {
                if (s.startsWith("Datastore:")) {
                    stores.add(s);
                    edges.add(edge(m, s));
                }
            }
        }
        int row = 0;
        for (String s : stores) {
            if (nodes.size() >= Thresholds.FLOW_MAX_NODES) break;
            nodes.add(at(node(s, "database", Names.forKey(s), Names.forKey(s)), maxCol + 1, row++));
        }
        Set<String> kept = new HashSet<>();
        for (Map<String, Object> n : nodes) kept.add((String) n.get("id"));
        edges.removeIf(e -> !kept.contains(e.get("from")) || !kept.contains(e.get("to")));
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("page", page);
        f.put("tag", tag);
        f.put("measured", false);
        f.put("label", "waiting for the first level");
        f.put("nodes", nodes);
        f.put("edges", edges);
        f.put("maxNodes", Thresholds.FLOW_MAX_NODES);
        f.put("maxDots", Thresholds.FLOW_MAX_DOTS);
        return f;
    }

    private static Map<String, Object> at(Map<String, Object> n, int col, int row) {
        n.put("col", col);
        n.put("row", row);
        return n;
    }

    private static String full(String key) {
        int c = key.indexOf(':');
        return c < 0 ? key : key.substring(c + 1);
    }

    /**
     * One measured level: {@code hotspots} as {@code RunQueries.hotspots} returns it for the level's run, and the
     * map's {@code trace} of the page.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> measured(String page, String tag, int users, Map<String, Object> hotspots, Map<String, Object> trace) {
        Map<String, Object> run = hotspots.get("run") instanceof Map<?, ?> r ? (Map<String, Object>) r : Map.of();
        double seconds = num(run.get("durationSeconds"));
        double rps = seconds > 0 ? num(run.get("requests")) / seconds : 0;
        MapPaths p = paths(trace);

        Map<String, Map<String, Object>> methods = new LinkedHashMap<>();
        Map<String, Object> pool = null;
        List<Map<String, Object>> stores = new ArrayList<>();
        Set<String> observedKinds = new HashSet<>();
        if (hotspots.get("hotspots") instanceof List<?> hs) {
            for (Object o : hs) {
                if (!(o instanceof Map<?, ?> h)) continue;
                String label = String.valueOf(h.get("label"));
                String key = String.valueOf(h.get("key"));
                double calls = num(h.get("callsPerRequest"));
                if (label.equals("Method")) {
                    if (calls <= 0) continue;
                    Map<String, Object> n = node(key, "method", Names.forKey(key), h.get("class") + "." + h.get("name"));
                    n.put("share", num(h.get("selfShare")));
                    n.put("callsPerRequest", calls);
                    n.put("msPerCall", round(num(h.get("totalMsPerRequest")) / calls));
                    n.put("totalMsPerRequest", num(h.get("totalMsPerRequest")));
                    n.put("uses", h.get("uses"));
                    methods.put(key, n);
                } else if (label.equals("ConnectionPool")) {
                    Object max = h.get("maxSize");
                    pool = node(key, "pool", "connection pool", "the database connection pool" + (max == null ? "" : ", " + max
                            + " connections"));
                    pool.put("share", num(h.get("selfShare")));
                    pool.put("waitShare", num(h.get("selfShare")));
                    pool.put("callsPerRequest", calls);
                    pool.put("msPerCall", calls > 0 ? round(num(h.get("selfMsPerRequest")) / calls) : 0);
                    if (run.get("poolSize") instanceof Number size) pool.put("size", size.intValue());
                } else if (label.equals("Datastore")) {
                    Map<String, Object> n = node(key, "database", Names.database(h.get("kind")), Names.database(h.get("kind")) + " (database calls)");
                    n.put("share", num(h.get("selfShare")));
                    n.put("callsPerRequest", calls);
                    n.put("msPerCall", calls > 0 ? round(num(h.get("selfMsPerRequest")) / calls) : 0);
                    stores.add(n);
                    observedKinds.add(String.valueOf(h.get("kind")));
                }
            }
        }
        double pageShare = hotspots.get("endpointSelf") instanceof Map<?, ?> es ? num(es.get("selfShare")) : 0;
        double outsideShare = 0;
        double unmappedShare = 0;
        if (run.get("unmatchedByKind") instanceof Map<?, ?> um) {
            for (Map.Entry<?, ?> e : um.entrySet()) {
                if ("CLIENT".equals(String.valueOf(e.getKey()))) outsideShare += num(e.getValue());
                else unmappedShare += num(e.getValue());
            }
        }

        // the node cap: the page, the pool, the databases and the unmatched groups stay; the methods with the least time go
        int fixed = 1 + (pool == null ? 0 : 1) + stores.size() + (outsideShare > 0 ? 1 : 0) + (unmappedShare > 0 ? 1 : 0);
        List<Map<String, Object>> ranked = new ArrayList<>(methods.values());
        ranked.sort(Comparator.comparingDouble((Map<String, Object> n) -> -num(n.get("share")))
                .thenComparingDouble(n -> -num(n.get("totalMsPerRequest"))).thenComparing(n -> (String) n.get("id")));
        int room = Math.max(0, Thresholds.FLOW_MAX_NODES - fixed);
        List<Map<String, Object>> dropped = new ArrayList<>();
        if (ranked.size() > room) {
            room = Math.max(0, room - 1); // one place for "other steps"
            dropped.addAll(ranked.subList(room, ranked.size()));
            for (Map<String, Object> d : dropped) methods.remove((String) d.get("id"));
        }

        // edges: the nearest traced ancestor on the map's paths (else the page) calls each traced method
        Map<String, String> parent = new LinkedHashMap<>();
        for (String m : methods.keySet()) parent.put(m, tracedAncestor(m, p, methods.keySet()));
        Map<String, Integer> depth = new HashMap<>();
        for (String m : methods.keySet()) depth.put(m, depthOf(m, parent, new HashSet<>()));

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Map<String, Object> pageNode = node("page", "page", page, page);
        pageNode.put("share", pageShare);
        pageNode.put("callsPerRequest", 1.0);
        nodes.add(at(pageNode, 0, 0));
        Map<Integer, Integer> rows = new HashMap<>();
        List<String> order = new ArrayList<>(methods.keySet());
        order.sort(Comparator.comparingInt((String m) -> depth.get(m)).thenComparing(m -> pathIndex(m, p)).thenComparing(m -> m));
        int maxCol = 0;
        for (String m : order) {
            int col = depth.get(m);
            maxCol = Math.max(maxCol, col);
            Map<String, Object> n = methods.get(m);
            nodes.add(at(n, col, rows.merge(col, 1, Integer::sum) - 1));
            Map<String, Object> e = edge(parent.get(m), m);
            e.put("callsPerRequest", n.get("callsPerRequest"));
            edges.add(e);
        }
        if (!dropped.isEmpty()) {
            Map<String, Object> other = node("other", "other", "other steps", dropped.size() + " more steps");
            other.put("share", round4(dropped.stream().mapToDouble(d -> num(d.get("share"))).sum()));
            other.put("callsPerRequest", round(dropped.stream().mapToDouble(d -> num(d.get("callsPerRequest"))).sum()));
            nodes.add(at(other, 1, rows.merge(1, 1, Integer::sum) - 1));
            Map<String, Object> e = edge("page", "other");
            e.put("callsPerRequest", other.get("callsPerRequest"));
            edges.add(e);
            maxCol = Math.max(maxCol, 1);
        }
        int dbCol = maxCol + 1;
        if (pool != null) {
            nodes.add(at(pool, maxCol + 1, 0));
            dbCol = maxCol + 2;
        }
        // the methods that use an observed database reach it through the pool
        List<String> dbCallers = new ArrayList<>();
        for (String m : order) {
            if (methods.get(m).get("uses") instanceof List<?> us) {
                for (Object u : us) {
                    if (u instanceof Map<?, ?> um && Boolean.TRUE.equals(um.get("observedInRun")) && observedKinds.contains(String.valueOf(um.get("kind")))) {
                        dbCallers.add(m);
                        break;
                    }
                }
            }
        }
        if (dbCallers.isEmpty() && !stores.isEmpty()) dbCallers.add(order.isEmpty() ? "page" : order.get(order.size() - 1));
        String into = pool != null ? (String) pool.get("id") : null;
        for (String m : dbCallers) {
            if (into != null) {
                Map<String, Object> e = edge(m, into);
                e.put("callsPerRequest", "page".equals(m) ? 1.0 : methods.get(m).get("callsPerRequest"));
                edges.add(e);
            }
        }
        int row = 0;
        for (Map<String, Object> s : stores) {
            nodes.add(at(s, dbCol, row++));
            if (into != null) {
                Map<String, Object> e = edge(into, (String) s.get("id"));
                e.put("callsPerRequest", s.get("callsPerRequest"));
                edges.add(e);
            } else {
                for (String m : dbCallers) {
                    Map<String, Object> e = edge(m, (String) s.get("id"));
                    e.put("callsPerRequest", s.get("callsPerRequest"));
                    edges.add(e);
                }
            }
        }
        int lastCol = dbCol;
        if (outsideShare > 0) {
            Map<String, Object> o = node("outside", "outside", "outside calls", "outside HTTP calls (the service is not named)");
            o.put("share", round4(outsideShare));
            nodes.add(at(o, lastCol, row++)); // no edge: which step calls out, and how often, is not measured
        }
        if (unmappedShare > 0) {
            Map<String, Object> o = node("unmapped", "unmapped", "not on the map", "time in steps the code map does not have");
            o.put("share", round4(unmappedShare));
            nodes.add(at(o, lastCol, row)); // no edge: no caller is known for time that is not on the map
        }

        // colours and dots
        double load = 0;
        Map<String, Map<String, Object>> byId = new HashMap<>();
        for (Map<String, Object> n : nodes) {
            n.put("band", band(num(n.get("share"))));
            n.remove("uses");
            n.remove("totalMsPerRequest");
            byId.put((String) n.get("id"), n);
        }
        for (Map<String, Object> e : edges) {
            Map<String, Object> to = byId.get((String) e.get("to"));
            double calls = e.get("callsPerRequest") instanceof Number c ? c.doubleValue() : 1;
            double rate = rps * calls;
            double travel = travelSeconds(num(to == null ? null : to.get("msPerCall")));
            e.put("rate", round(rate));
            e.put("travelSeconds", travel);
            load += rate * travel;
        }
        markHeaviest(edges);
        int dotScale = (int) Math.max(1, Math.ceil(load / Thresholds.FLOW_MAX_DOTS));
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("page", page);
        f.put("tag", tag);
        f.put("measured", true);
        f.put("users", users);
        f.put("runId", run.get("id"));
        f.put("label", "Level " + users + " users, measured");
        f.put("requestsPerSecond", round(rps));
        f.put("sampleRatio", run.get("sampleRatio"));
        f.put("tracedRequests", run.get("tracedRequests"));
        f.put("dotScale", dotScale);
        f.put("maxDots", Thresholds.FLOW_MAX_DOTS);
        f.put("maxNodes", Thresholds.FLOW_MAX_NODES);
        f.put("nodes", nodes);
        f.put("edges", edges);
        return f;
    }

    /**
     * The edge with the most calls per request gets {@code heaviest: true} (the page draws it thicker, in the bad
     * colour, its times label larger): only when that is more than one call per request; the first of equals.
     */
    static void markHeaviest(List<Map<String, Object>> edges) {
        Map<String, Object> top = null;
        double most = 1;
        for (Map<String, Object> e : edges) {
            double c = e.get("callsPerRequest") instanceof Number n ? n.doubleValue() : 0;
            if (c > most) {
                most = c;
                top = e;
            }
        }
        if (top != null) top.put("heaviest", true);
    }

    /** The nearest ancestor of {@code m} on the map's call paths that the traces saw; the page when there is none. */
    static String tracedAncestor(String m, MapPaths p, Set<String> traced) {
        Map<String, Set<String>> callers = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : p.calls().entrySet()) {
            for (String to : e.getValue()) callers.computeIfAbsent(to, x -> new LinkedHashSet<>()).add(e.getKey());
        }
        Deque<String> queue = new ArrayDeque<>(callers.getOrDefault(m, Set.of()));
        Set<String> seen = new HashSet<>(queue);
        while (!queue.isEmpty()) {
            String c = queue.poll();
            if (traced.contains(c) && !c.equals(m)) return c;
            for (String up : callers.getOrDefault(c, Set.of())) if (seen.add(up)) queue.add(up);
        }
        return "page";
    }

    private static int depthOf(String m, Map<String, String> parent, Set<String> seen) {
        String up = parent.get(m);
        if (up == null || up.equals("page") || !seen.add(m)) return 1;
        return depthOf(up, parent, seen) + 1;
    }

    private static int pathIndex(String m, MapPaths p) {
        int i = 0;
        for (String k : p.nodes().keySet()) {
            if (k.equals(m)) return i;
            i++;
        }
        return Integer.MAX_VALUE;
    }

    private static double round(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }
}
