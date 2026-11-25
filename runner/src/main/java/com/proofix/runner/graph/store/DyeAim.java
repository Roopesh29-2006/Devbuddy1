package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import ai.relatedb.RelateException;
import com.proofix.runner.graph.GraphBuilder;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphRules;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * "Aims the dye" for the angiogram: every Method node reachable from an endpoint over
 * HANDLED_BY|CALLS (the same fixed shortest-path query and depth as {@code ask trace}), grouped
 * by class, as the OpenTelemetry agent's method include list
 * ({@code otel.instrumentation.methods.include}: {@code pkg.Cls[m1,m2];pkg.Other[m3]}).
 * The graph is opened read-only. Overloads collapse into one method name (the agent matches
 * by name). Every class and method name must be a plain Java identifier path, or the aim is
 * refused, so nothing unexpected reaches the agent configuration.
 *
 * <p>Plain accessors are left out: a name whose every reachable overload takes no arguments
 * and looks like {@code getX()} or {@code isX()}. Each dyed call is a span, and on entity getters
 * called once per row that adds two spans per row of pure overhead (enough for the agent to
 * drop spans under load). Skipped names are reported in {@link Aim#skippedAccessors()}.
 */
public final class DyeAim {
    private DyeAim() {}

    private static final int PATH_LEN = GraphBuilder.MAX_DEPTH + 1;
    /** Methods in one include list at most; more is refused rather than silently cut. */
    public static final int MAX_METHODS = 2_000;

    /** HikariDataSource's DataSource entry point: covers the queue wait for a free connection. */
    public static final String POOL_METHOD = "getConnection";

    private static final Pattern ACCESSOR = Pattern.compile("(get|is)[A-Z0-9_][A-Za-z0-9_$]*");

    /**
     * The aim: method names by class (both sorted), the accessors left out ({@code Cls.name},
     * sorted) and whether the endpoint hit the depth limit.
     */
    public record Aim(String method, String path, SortedMap<String, SortedSet<String>> methodsByClass,
                      SortedSet<String> skippedAccessors, boolean depthLimitReached) {
        public int methodCount() {
            return methodsByClass.values().stream().mapToInt(SortedSet::size).sum();
        }

        /** The agent setting value, e.g. {@code p.A[a,b];p.B[c]}. */
        public String includeSetting() {
            List<String> parts = new ArrayList<>();
            methodsByClass.forEach((cls, ms) -> parts.add(cls + "[" + String.join(",", ms) + "]"));
            return String.join(";", parts);
        }
    }

    public static Aim aim(java.nio.file.Path graph, String method, String path)
            throws GraphStore.GraphStoreException, AimException {
        String m = method == null ? "" : method.toUpperCase(Locale.ROOT);
        if (m.isEmpty() || path == null || path.isEmpty()) throw new AimException("endpoint must be \"<METHOD> <PATH>\"");
        try {
            RelateNative.ensureVerified();
        } catch (RelateNative.NativeException e) {
            throw new GraphStore.GraphStoreException(e.getMessage());
        }
        if (!Files.isRegularFile(graph, LinkOption.NOFOLLOW_LINKS)) {
            throw new GraphStore.GraphStoreException("graph file not found");
        }
        Map<String, Object> params = Map.of("method", m, "path", path);
        try (Database db = Database.openReadOnly(graph.toString()); Database.Connection c = db.connect()) {
            GraphQueries.info(c);
            List<List<Object>> eps = c.query("MATCH (e:Endpoint) WHERE e.method = $method AND e.path = $path "
                    + "RETURN e.key, e.beyondDepthLimit", params).rows();
            if (eps.isEmpty()) throw new AimException("endpoint " + m + " " + path + " is not in the graph");
            boolean deep = eps.stream().anyMatch(r -> Boolean.TRUE.equals(r.get(1)));
            List<List<Object>> rows = c.query("MATCH (e:Endpoint) WHERE e.method = $method AND e.path = $path "
                    + "MATCH (m:Method) MATCH p = allShortestPaths((e)-[:HANDLED_BY|CALLS*1.." + PATH_LEN + "]->(m)) "
                    + "RETURN DISTINCT m.class, m.name, m.fqn LIMIT " + (GraphQueries.MAX_ROWS + 1), params).rows();
            if (rows.size() > GraphQueries.MAX_ROWS) throw new AimException("too many reachable methods to aim at");
            // class -> name -> true while every overload seen so far is a plain accessor
            SortedMap<String, SortedMap<String, Boolean>> seen = new TreeMap<>();
            for (List<Object> r : rows) {
                String cls = (String) r.get(0);
                String name = (String) r.get(1);
                String fqn = (String) r.get(2);
                if (!isQualifiedName(cls) || !isIdentifier(name)) {
                    throw new AimException("a reachable method has a name the agent setting cannot hold safely");
                }
                boolean accessor = ACCESSOR.matcher(name).matches() && fqn != null && fqn.endsWith("." + name + "()");
                seen.computeIfAbsent(cls, k -> new TreeMap<>()).merge(name, accessor, Boolean::logicalAnd);
            }
            SortedMap<String, SortedSet<String>> frozen = new TreeMap<>();
            SortedSet<String> skipped = new TreeSet<>();
            seen.forEach((cls, names) -> {
                SortedSet<String> keep = new TreeSet<>();
                names.forEach((name, accessor) -> {
                    if (accessor) skipped.add(cls + "." + name);
                    else keep.add(name);
                });
                if (!keep.isEmpty()) frozen.put(cls, Collections.unmodifiableSortedSet(keep));
            });
            // The connection pool is library code, so no Method node reaches it: when the graph has a
            // HikariCP pool, its getConnection (the wait for a free connection) is dyed as well.
            if (!c.query("MATCH (p:" + GraphModel.CONNECTION_POOL + ") WHERE p.kind = $kind RETURN p.key",
                    Map.of("kind", GraphRules.POOL_KIND)).rows().isEmpty()) {
                SortedSet<String> pool = new TreeSet<>(frozen.getOrDefault(GraphRules.HIKARI_DATASOURCE, new TreeSet<>()));
                pool.add(POOL_METHOD);
                frozen.put(GraphRules.HIKARI_DATASOURCE, Collections.unmodifiableSortedSet(pool));
            }
            Aim aim = new Aim(m, path, Collections.unmodifiableSortedMap(frozen),
                    Collections.unmodifiableSortedSet(skipped), deep);
            if (aim.methodCount() > MAX_METHODS) {
                throw new AimException(aim.methodCount() + " reachable methods; at most " + MAX_METHODS + " can be aimed at");
            }
            return aim;
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    /** An aim that cannot be made as asked (unknown endpoint, unsafe names). */
    public static final class AimException extends Exception {
        public AimException(String message) {
            super(message);
        }
    }

    public static boolean isIdentifier(String s) {
        if (s == null || s.isEmpty() || !Character.isJavaIdentifierStart(s.charAt(0)) || s.charAt(0) == '$') return false;
        for (int i = 1; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (!Character.isJavaIdentifierPart(ch) || Character.isIdentifierIgnorable(ch)) return false;
        }
        return s.chars().allMatch(ch -> ch < 128);
    }

    public static boolean isQualifiedName(String s) {
        if (s == null || s.isEmpty()) return false;
        for (String part : s.split("\\.", -1)) {
            if (!isIdentifier(part)) return false;
        }
        return true;
    }
}
