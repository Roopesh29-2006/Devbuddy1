package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import ai.relatedb.RelateException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.angio.SpanMatcher;
import com.proofix.runner.graph.GraphModel;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Puts one measured run BESIDE the code graph: a {@code Run} node and its RAN_AGAINST, MEASURED
 * and OBSERVED_DATASTORE edges. Existing nodes, edges and their evidence are never changed; the
 * store version stays {@link GraphStore#STORE_VERSION} because the change is purely additive and
 * {@code ask}/{@code aim} only walk HANDLED_BY|CALLS|USES|NEEDS.
 *
 * <p>Write safety (as {@link GraphStore}): the graph is copied to a temp file next to it, the run
 * is written in one transaction, and the copy atomically replaces the original. On any failure
 * the temp file is removed and the original is untouched. Re-mapping a run first removes that
 * run's own Run node and edges (by id), so mapping twice never duplicates.
 *
 * <p>Nothing but the fixed fields below is stored: the run id is the run folder name (checked
 * against {@link #RUN_ID}), never a path, user or host name.
 */
public final class RunStore {
    private RunStore() {}

    public static final String RUN = "Run";
    public static final String RAN_AGAINST = "RAN_AGAINST";
    public static final String MEASURED = "MEASURED";
    public static final String OBSERVED_DATASTORE = "OBSERVED_DATASTORE";
    public static final String MEASURED_POOL = "MEASURED_POOL";
    /** Run.poolSizeSource values (as written by LiveSettings). */
    public static final Set<String> POOL_SOURCES = Set.of("start-script override", "not overridden at start", "unknown");
    public static final String RULE = "angio-measured";
    /** A measure run folder name, or a step-up folder name plus "-users-NNN". */
    public static final Pattern RUN_ID = Pattern.compile("\\d{8}-\\d{6}-[0-9a-f]{6}(-users-\\d{3})?");
    public static final Set<String> KINDS = Set.of("measure", "stepup-level");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The graph could be read but not replaced (for example another program has it open). */
    public static final class WriteException extends GraphStore.GraphStoreException {
        public WriteException(String message) {
            super(message);
        }
    }

    /** One MEASURED edge: per traced request, and the share of the endpoint's server time. */
    public record Measured(String methodKey, double callsPerRequest, double totalMsPerRequest, double selfMsPerRequest,
                           double selfShare, long spanCount, boolean byName) {}

    /** One OBSERVED_DATASTORE edge. */
    public record Observed(String datastoreKey, double callsPerRequest, double selfMsPerRequest, double selfShare) {}

    /** One MEASURED_POOL edge: the waits for a connection, per traced request. */
    public record Pooled(String poolKey, double callsPerRequest, double totalMsPerRequest, double selfMsPerRequest,
                         double selfShare, long spanCount) {}

    /**
     * Everything stored for one run. {@code endpointSelf*}: the endpoint span's own time (on
     * RAN_AGAINST). {@code unmatchedByKind}: span kind name -> share. {@code poolSize}: the size the
     * app's pool was set to at start (null unless known), {@code poolSizeSource} one of {@link #POOL_SOURCES}.
     * {@code rateLimited}: responses from the app's rate limiter (429, or 503 with Retry-After); null
     * when the run folder does not say (made before 2B-2a).
     */
    public record RunData(String id, String kind, String endpointKey, long users, double durationSeconds, String startedAt,
                          double sampleRatio, long tracedRequests, long requests, double avgMs, double p95Ms, long errors,
                          String agentVersion, double endpointSelfMsPerRequest, double endpointSelfShare,
                          List<Measured> measured, List<Observed> observed, double unmatchedShare,
                          Map<String, Double> unmatchedByKind, List<Pooled> pooled, Long poolSize, String poolSizeSource,
                          Long rateLimited) {
        public RunData {
            measured = List.copyOf(measured);
            observed = List.copyOf(observed);
            unmatchedByKind = Map.copyOf(unmatchedByKind);
            pooled = List.copyOf(pooled);
        }

        /** A run whose rate-limited count is not known. */
        public RunData(String id, String kind, String endpointKey, long users, double durationSeconds, String startedAt,
                       double sampleRatio, long tracedRequests, long requests, double avgMs, double p95Ms, long errors,
                       String agentVersion, double endpointSelfMsPerRequest, double endpointSelfShare,
                       List<Measured> measured, List<Observed> observed, double unmatchedShare,
                       Map<String, Double> unmatchedByKind, List<Pooled> pooled, Long poolSize, String poolSizeSource) {
            this(id, kind, endpointKey, users, durationSeconds, startedAt, sampleRatio, tracedRequests, requests, avgMs, p95Ms,
                    errors, agentVersion, endpointSelfMsPerRequest, endpointSelfShare, measured, observed, unmatchedShare,
                    unmatchedByKind, pooled, poolSize, poolSizeSource, null);
        }

        /** A run without pool measurements (no ConnectionPool node, or made before 2B-1b-3). */
        public RunData(String id, String kind, String endpointKey, long users, double durationSeconds, String startedAt,
                       double sampleRatio, long tracedRequests, long requests, double avgMs, double p95Ms, long errors,
                       String agentVersion, double endpointSelfMsPerRequest, double endpointSelfShare,
                       List<Measured> measured, List<Observed> observed, double unmatchedShare,
                       Map<String, Double> unmatchedByKind) {
            this(id, kind, endpointKey, users, durationSeconds, startedAt, sampleRatio, tracedRequests, requests, avgMs, p95Ms,
                    errors, agentVersion, endpointSelfMsPerRequest, endpointSelfShare, measured, observed, unmatchedShare,
                    unmatchedByKind, List.of(), null, "unknown");
        }
    }

    /** Test seam: runs after the copy is written and closed, before it replaces the original. */
    interface Hook {
        void beforeReplace(Path tmp, Path target) throws IOException;
    }

    /**
     * The graph nodes a run's spans can match: the endpoint (refused when missing), every Method
     * node and the Datastore kinds. The graph is opened read-only.
     */
    public static SpanMatcher.Catalog catalog(Path graph, String method, String path)
            throws GraphStore.GraphStoreException, DyeAim.AimException {
        String m = method.toUpperCase(Locale.ROOT);
        openable(graph);
        try (Database db = Database.openReadOnly(graph.toString()); Database.Connection c = db.connect()) {
            GraphQueries.info(c);
            List<List<Object>> eps = c.query("MATCH (e:Endpoint) WHERE e.method = $method AND e.path = $path RETURN e.key ORDER BY e.key",
                    Map.of("method", m, "path", path)).rows();
            if (eps.isEmpty()) throw new DyeAim.AimException("endpoint " + m + " " + path + " is not in the graph");
            List<SpanMatcher.MethodRef> methods = new ArrayList<>();
            for (List<Object> r : c.query("MATCH (n:Method) RETURN n.key, n.class, n.name ORDER BY n.key").rows()) {
                methods.add(new SpanMatcher.MethodRef((String) r.get(0), (String) r.get(1), (String) r.get(2)));
            }
            Set<String> kinds = new TreeSet<>();
            for (List<Object> r : c.query("MATCH (d:Datastore) RETURN d.kind").rows()) {
                if (r.get(0) instanceof String k) kinds.add(k);
            }
            Set<String> pools = new TreeSet<>();
            for (List<Object> r : c.query("MATCH (p:" + GraphModel.CONNECTION_POOL + ") RETURN p.kind").rows()) {
                if (r.get(0) instanceof String k) pools.add(k);
            }
            return new SpanMatcher.Catalog(new SpanMatcher.EndpointRef((String) eps.get(0).get(0), m, path), methods, kinds, pools);
        } catch (RelateException e) {
            throw new GraphStore.GraphStoreException("graph could not be read (" + e.getCode() + ")");
        }
    }

    public static void write(Path graph, RunData run) throws GraphStore.GraphStoreException {
        write(graph, run, (tmp, target) -> { });
    }

    static void write(Path graph, RunData run, Hook hook) throws GraphStore.GraphStoreException {
        check(run);
        openable(graph);
        Path t = graph.toAbsolutePath().normalize();
        Path tmp = t.resolveSibling("." + t.getFileName() + "." + HexFormat.of().formatHex(randomBytes()) + ".tmp" + GraphStore.SUFFIX);
        boolean moved = false;
        try {
            Files.copy(t, tmp, LinkOption.NOFOLLOW_LINKS);
            try (Database db = Database.open(tmp.toString()); Database.Connection c = db.connect()) {
                GraphQueries.info(c);
                c.begin();
                try {
                    writeRun(c, run);
                    c.commit();
                } catch (RuntimeException e) {
                    try {
                        c.rollback();
                    } catch (RelateException ignored) {
                        // the transaction may already be gone; the temp file is deleted below
                    }
                    throw e;
                }
                db.checkpoint();
            }
            try {
                hook.beforeReplace(tmp, t);
                Files.move(tmp, t, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (FileSystemException e) { // includes AccessDeniedException (Windows: file open elsewhere)
                throw new WriteException("the graph file could not be replaced; another program may have it open"
                        + " (close it and try again). The graph was not changed");
            }
            moved = true;
        } catch (GraphStore.GraphStoreException e) {
            throw e;
        } catch (RelateException e) {
            throw new WriteException("graph could not be written (" + e.getCode() + "). The graph was not changed");
        } catch (IOException e) {
            throw new WriteException("graph could not be copied for writing. The graph was not changed");
        } catch (RuntimeException e) {
            throw new WriteException("graph could not be written. The graph was not changed");
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort: a leftover temp file never replaces the target
                }
            }
        }
    }

    private static void openable(Path graph) throws GraphStore.GraphStoreException {
        try {
            RelateNative.ensureVerified();
        } catch (RelateNative.NativeException e) {
            throw new GraphStore.GraphStoreException(e.getMessage());
        }
        if (!Files.isRegularFile(graph, LinkOption.NOFOLLOW_LINKS)) throw new GraphStore.GraphStoreException("graph file not found");
    }

    /** Refuses anything that is not the fixed shape (so no path or free text can slip in). */
    static void check(RunData r) throws GraphStore.GraphStoreException {
        if (r.id() == null || !RUN_ID.matcher(r.id()).matches()) throw new GraphStore.GraphStoreException("run id is not a run folder name");
        if (!KINDS.contains(r.kind())) throw new GraphStore.GraphStoreException("unknown run kind");
        if (r.startedAt() == null || !r.startedAt().matches("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z")) {
            throw new GraphStore.GraphStoreException("run start time is not an ISO instant");
        }
        if (r.agentVersion() == null || !r.agentVersion().matches("[0-9A-Za-z.\\-]{1,32}")) {
            throw new GraphStore.GraphStoreException("agent version is not a version");
        }
        if (!POOL_SOURCES.contains(r.poolSizeSource())) throw new GraphStore.GraphStoreException("unknown pool size source");
        if (r.poolSize() != null && (r.poolSize() < 1 || r.poolSize() > 10_000)) {
            throw new GraphStore.GraphStoreException("pool size out of range");
        }
        for (String k : r.unmatchedByKind().keySet()) {
            if (!k.matches("[A-Z]{1,16}")) throw new GraphStore.GraphStoreException("unmatched kinds must be span kind names");
        }
        if (r.endpointKey() == null || !r.endpointKey().startsWith(GraphModel.ENDPOINT + ":")) {
            throw new GraphStore.GraphStoreException("not an endpoint key");
        }
    }

    private static void writeRun(Database.Connection c, RunData r) {
        Map<String, Object> id = Map.of("id", r.id());
        c.query("MATCH (n:" + RUN + ") WHERE n.id = $id DETACH DELETE n", id);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", r.id());
        p.put("kind", r.kind());
        p.put("users", r.users());
        p.put("durationSeconds", r.durationSeconds());
        p.put("startedAt", r.startedAt());
        p.put("sampleRatio", r.sampleRatio());
        p.put("tracedRequests", r.tracedRequests());
        p.put("requests", r.requests());
        p.put("avgMs", r.avgMs());
        p.put("p95Ms", r.p95Ms());
        p.put("errors", r.errors());
        if (r.rateLimited() != null) p.put("rateLimited", r.rateLimited());
        p.put("agentVersion", r.agentVersion());
        p.put("unmatchedShare", r.unmatchedShare());
        p.put("unmatchedByKind", json(new java.util.TreeMap<>(r.unmatchedByKind())));
        if (r.poolSize() != null) p.put("poolSize", r.poolSize());
        p.put("poolSizeSource", r.poolSizeSource());
        p.put("rule", RULE);
        c.query("CREATE (n:" + RUN + ") SET n += $props", Map.of("props", p));
        String evidence = json(evidence(r));

        Map<String, Object> ran = new HashMap<>();
        ran.put("selfMsPerRequest", r.endpointSelfMsPerRequest());
        ran.put("selfShare", r.endpointSelfShare());
        ran.put("rule", RULE);
        ran.put("evidence", evidence);
        c.query("MATCH (n:" + RUN + ") WHERE n.id = $id MATCH (e:" + GraphModel.ENDPOINT + ") WHERE e.key = $key "
                + "CREATE (n)-[x:" + RAN_AGAINST + "]->(e) SET x += $props", Map.of("id", r.id(), "key", r.endpointKey(), "props", ran));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Measured m : r.measured()) {
            Map<String, Object> e = new HashMap<>();
            e.put("callsPerRequest", m.callsPerRequest());
            e.put("totalMsPerRequest", m.totalMsPerRequest());
            e.put("selfMsPerRequest", m.selfMsPerRequest());
            e.put("selfShare", m.selfShare());
            e.put("spanCount", m.spanCount());
            e.put("match", m.byName() ? "by-name" : "exact");
            e.put("rule", RULE);
            e.put("evidence", evidence);
            rows.add(Map.of("key", m.methodKey(), "props", e));
        }
        if (!rows.isEmpty()) {
            c.query("UNWIND $rows AS r MATCH (n:" + RUN + ") WHERE n.id = $id MATCH (m:" + GraphModel.METHOD + ") WHERE m.key = r.key "
                    + "CREATE (n)-[x:" + MEASURED + "]->(m) SET x += r.props", Map.of("id", r.id(), "rows", rows));
        }
        rows = new ArrayList<>();
        for (Observed o : r.observed()) {
            Map<String, Object> e = new HashMap<>();
            e.put("callsPerRequest", o.callsPerRequest());
            e.put("selfMsPerRequest", o.selfMsPerRequest());
            e.put("selfShare", o.selfShare());
            e.put("rule", RULE);
            e.put("evidence", evidence);
            rows.add(Map.of("key", o.datastoreKey(), "props", e));
        }
        if (!rows.isEmpty()) {
            c.query("UNWIND $rows AS r MATCH (n:" + RUN + ") WHERE n.id = $id MATCH (d:" + GraphModel.DATASTORE + ") WHERE d.key = r.key "
                    + "CREATE (n)-[x:" + OBSERVED_DATASTORE + "]->(d) SET x += r.props", Map.of("id", r.id(), "rows", rows));
        }
        rows = new ArrayList<>();
        for (Pooled o : r.pooled()) {
            Map<String, Object> e = new HashMap<>();
            e.put("callsPerRequest", o.callsPerRequest());
            e.put("totalMsPerRequest", o.totalMsPerRequest());
            e.put("selfMsPerRequest", o.selfMsPerRequest());
            e.put("selfShare", o.selfShare());
            e.put("spanCount", o.spanCount());
            e.put("rule", RULE);
            e.put("evidence", evidence);
            rows.add(Map.of("key", o.poolKey(), "props", e));
        }
        if (!rows.isEmpty()) {
            c.query("UNWIND $rows AS r MATCH (n:" + RUN + ") WHERE n.id = $id MATCH (p:" + GraphModel.CONNECTION_POOL + ") WHERE p.key = r.key "
                    + "CREATE (n)-[x:" + MEASURED_POOL + "]->(p) SET x += r.props", Map.of("id", r.id(), "rows", rows));
        }
    }

    private static Map<String, Object> evidence(RunData r) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("rule", RULE);
        e.put("runId", r.id());
        e.put("samples", r.tracedRequests());
        return e;
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("run serialization failed");
        }
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return b;
    }
}
