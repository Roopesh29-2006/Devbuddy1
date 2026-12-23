package com.proofix.runner.angio;

import com.fasterxml.jackson.databind.JsonNode;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphRules;
import com.proofix.runner.graph.store.DyeAim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Matches trace spans to code-graph nodes (pure logic, no I/O).
 *
 * <p><b>Allowlist.</b> {@link #read} copies only these fields of an OTLP span into a
 * {@link Span}: trace id, span id, parent span id, kind, start and end time, and the attributes
 * {@code http.request.method}/{@code http.method}, {@code http.route}/{@code url.path}/
 * {@code http.target}, {@code code.namespace}, {@code code.function}, {@code code.function.name}
 * and {@code db.system}/{@code db.system.name}. Every other attribute ({@code db.statement},
 * {@code server.address}, {@code db.connection_string}, {@code process.command_line}, ...) and
 * the span name are never read, so they cannot reach the graph or any output.
 *
 * <p><b>Rules</b>, in order:
 * <ol>
 *   <li>SERVER span with the run's HTTP method and route -> the Endpoint node.</li>
 *   <li>A span with a database system -> the Datastore node of that kind (fixed table
 *   {@link #DB_SYSTEMS}); an unknown system, or a kind the graph has no node for, is unmatched.</li>
 *   <li>A span with code attributes (dyed methods and Spring Data repository spans alike) -> the
 *   Method node with that class and name. Old names: {@code code.namespace} +
 *   {@code code.function}; new names: {@code code.function.name} holding {@code pkg.Cls.method}
 *   (split on the last dot), or a bare name next to {@code code.namespace}. Several Method nodes
 *   with that class and name (overloads; the agent reports names only) -> the first by key,
 *   marked {@code by-name}. Names that are not plain Java identifiers are unmatched.</li>
 *   <li>The connection pool's dyed method ({@link #POOL_METHODS}, e.g.
 *   {@code HikariDataSource.getConnection}) -> the ConnectionPool node, when the graph has one;
 *   checked before the Method lookup.</li>
 *   <li>Anything else is unmatched, recorded by span KIND only, never by name.</li>
 * </ol>
 */
public final class SpanMatcher {
    private SpanMatcher() {}

    public static final int KIND_UNSPECIFIED = 0;
    public static final int KIND_INTERNAL = 1;
    public static final int KIND_SERVER = 2;
    public static final int KIND_CLIENT = 3;
    public static final int KIND_PRODUCER = 4;
    public static final int KIND_CONSUMER = 5;

    /** db.system value -> Datastore kind in the graph. */
    public static final Map<String, String> DB_SYSTEMS = Map.of(
            "postgresql", "POSTGRESQL",
            "h2", "H2",
            "mysql", "MYSQL",
            "mariadb", "MARIADB",
            "mongodb", "MONGODB",
            "redis", "REDIS",
            "sqlite", "SQLITE"); // only maps of apps without Java have this node

    /** The allowlisted fields of one span; nothing else is ever kept. Missing values are null. */
    public record Span(String traceId, String spanId, String parentId, int kind, long startNanos, long endNanos,
                       String httpMethod, String httpRoute, String urlPath,
                       String codeNamespace, String codeFunction, String codeFunctionName, String dbSystem) {
        public long durationNanos() {
            return Math.max(0, endNanos - startNanos);
        }
    }

    /** An Endpoint node: key, HTTP method and path. */
    public record EndpointRef(String key, String method, String path) {}

    /** A Method node: key, declaring class (fully qualified) and simple name. */
    public record MethodRef(String key, String cls, String name) {}

    /**
     * What the graph offers to match against: the run's endpoint, all Method nodes and the kinds
     * of the Datastore nodes ({@code "POSTGRESQL"}, ...).
     */
    public record Catalog(EndpointRef endpoint, List<MethodRef> methods, Set<String> datastoreKinds, Set<String> poolKinds) {
        public Catalog {
            methods = List.copyOf(methods);
            datastoreKinds = Collections.unmodifiableSet(new TreeSet<>(datastoreKinds));
            poolKinds = Collections.unmodifiableSet(new TreeSet<>(poolKinds));
        }

        /** A graph without ConnectionPool nodes (made before Build 2B-1b-3, or with no JDBC pool). */
        public Catalog(EndpointRef endpoint, List<MethodRef> methods, Set<String> datastoreKinds) {
            this(endpoint, methods, datastoreKinds, Set.of());
        }
    }

    /**
     * Pool class -> {ConnectionPool kind, method}: the dyed DataSource entry point whose span is the
     * wait for a free connection ({@code DyeAim} adds it to the include list).
     */
    public static final Map<String, String[]> POOL_METHODS = Map.of(
            GraphRules.HIKARI_DATASOURCE, new String[] {GraphRules.POOL_KIND, DyeAim.POOL_METHOD});

    public enum Target { ENDPOINT, METHOD, DATASTORE, POOL, UNMATCHED }

    /**
     * A match. {@code key} is the node key (for UNMATCHED: null); {@code byName} is true when
     * several overloads shared the name; {@code unmatchedKind} is the span kind name for UNMATCHED.
     */
    public record Match(Target target, String key, boolean byName, String unmatchedKind) {
        static Match unmatched(int kind) {
            return new Match(Target.UNMATCHED, null, false, kindName(kind));
        }
    }

    /** A matcher bound to one catalog (lookup table built once). */
    public static final class Matcher {
        private final Catalog catalog;
        /** "cls\u0000name" -> keys, sorted. */
        private final Map<String, List<String>> byClassAndName = new HashMap<>();

        public Matcher(Catalog catalog) {
            this.catalog = catalog;
            for (MethodRef m : catalog.methods()) {
                if (m.cls() == null || m.name() == null) continue;
                byClassAndName.computeIfAbsent(m.cls() + "\u0000" + m.name(), k -> new ArrayList<>()).add(m.key());
            }
            byClassAndName.values().forEach(Collections::sort);
        }

        public Match match(Span s) {
            EndpointRef ep = catalog.endpoint();
            if (s.kind() == KIND_SERVER && ep != null && isEndpoint(s, ep.method(), ep.path())) {
                return new Match(Target.ENDPOINT, ep.key(), false, null);
            }
            if (s.dbSystem() != null) {
                String kind = DB_SYSTEMS.get(s.dbSystem().toLowerCase(Locale.ROOT));
                if (kind != null && catalog.datastoreKinds().contains(kind)) {
                    return new Match(Target.DATASTORE, "Datastore:" + kind, false, null);
                }
                return Match.unmatched(s.kind());
            }
            String[] cm = classAndMethod(s);
            if (cm != null) {
                String[] pool = POOL_METHODS.get(cm[0]);
                if (pool != null && pool[1].equals(cm[1]) && catalog.poolKinds().contains(pool[0])) {
                    return new Match(Target.POOL, GraphModel.CONNECTION_POOL + ":" + pool[0], false, null);
                }
                List<String> keys = byClassAndName.get(cm[0] + "\u0000" + cm[1]);
                if (keys != null && !keys.isEmpty()) return new Match(Target.METHOD, keys.get(0), keys.size() > 1, null);
            }
            return Match.unmatched(s.kind());
        }
    }

    /** True for a span of the endpoint: method by http.request.method; route by http.route, else url.path. */
    public static boolean isEndpoint(Span s, String method, String path) {
        if (s.httpMethod() == null || !s.httpMethod().equalsIgnoreCase(method)) return false;
        return s.httpRoute() != null ? s.httpRoute().equals(path) : path.equals(s.urlPath());
    }

    /** {class, method} from the code attributes (both generations), or null when absent or unsafe. */
    static String[] classAndMethod(Span s) {
        String cls = null;
        String name = null;
        if (s.codeFunctionName() != null) {
            String f = s.codeFunctionName();
            int dot = f.lastIndexOf('.');
            if (dot > 0) {
                cls = f.substring(0, dot);
                name = f.substring(dot + 1);
            } else {
                cls = s.codeNamespace();
                name = f;
            }
        } else if (s.codeFunction() != null) {
            cls = s.codeNamespace();
            name = s.codeFunction();
        }
        if (!DyeAim.isQualifiedName(cls) || !DyeAim.isIdentifier(name)) return null;
        return new String[] {cls, name};
    }

    /**
     * Copies the allowlisted fields of one OTLP JSON span. Only the attribute keys named in the
     * class comment are looked at; their values are kept only if they are strings.
     */
    public static Span read(JsonNode span) {
        String httpMethod = null;
        String httpRoute = null;
        String urlPath = null;
        String ns = null;
        String fn = null;
        String fnName = null;
        String db = null;
        for (JsonNode a : span.path("attributes")) {
            String k = a.path("key").asText("");
            switch (k) {
                case "http.request.method", "http.method" -> httpMethod = str(a);
                case "http.route" -> httpRoute = str(a);
                case "url.path", "http.target" -> {
                    if (urlPath == null) urlPath = str(a);
                }
                case "code.namespace" -> ns = str(a);
                case "code.function" -> fn = str(a);
                case "code.function.name" -> fnName = str(a);
                case "db.system", "db.system.name" -> {
                    if (db == null) db = str(a);
                }
                default -> { } // never read
            }
        }
        return new Span(text(span, "traceId"), text(span, "spanId"), text(span, "parentSpanId"), kind(span.path("kind")),
                span.path("startTimeUnixNano").asLong(0), span.path("endTimeUnixNano").asLong(0),
                httpMethod, httpRoute, urlPath, ns, fn, fnName, db);
    }

    private static String text(JsonNode span, String field) {
        String v = span.path(field).asText("");
        return v.isEmpty() ? null : v;
    }

    private static String str(JsonNode attribute) {
        JsonNode v = attribute.path("value").path("stringValue");
        return v.isTextual() ? v.asText() : null;
    }

    /** OTLP JSON uses the enum number; protobuf JSON may use the name. */
    public static int kind(JsonNode k) {
        if (k.isNumber()) {
            int v = k.asInt();
            return v >= 0 && v <= 5 ? v : KIND_UNSPECIFIED;
        }
        return switch (k.asText("")) {
            case "SPAN_KIND_INTERNAL" -> KIND_INTERNAL;
            case "SPAN_KIND_SERVER" -> KIND_SERVER;
            case "SPAN_KIND_CLIENT" -> KIND_CLIENT;
            case "SPAN_KIND_PRODUCER" -> KIND_PRODUCER;
            case "SPAN_KIND_CONSUMER" -> KIND_CONSUMER;
            default -> KIND_UNSPECIFIED;
        };
    }

    public static String kindName(int kind) {
        return switch (kind) {
            case KIND_INTERNAL -> "INTERNAL";
            case KIND_SERVER -> "SERVER";
            case KIND_CLIENT -> "CLIENT";
            case KIND_PRODUCER -> "PRODUCER";
            case KIND_CONSUMER -> "CONSUMER";
            default -> "UNSPECIFIED";
        };
    }
}
