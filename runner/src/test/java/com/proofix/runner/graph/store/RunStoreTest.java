package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import ai.relatedb.Node;
import ai.relatedb.Relationship;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunStoreTest {

    @TempDir
    Path tmp;

    Path graph;

    static final String EP = "Endpoint:POST /checkout";
    static final String SVC = "Method:shop.CheckoutService.checkout()";
    static final String REPO = "Method:shop.CartItemRepository.findById()";

    static FactEvidence ev() {
        return new FactEvidence("r", "X.java", 1, "abc", "sha");
    }

    static GraphModel.Node method(String cls, String name) {
        Map<String, Object> p = new HashMap<>();
        String fqn = cls + "." + name + "()";
        p.put("fqn", fqn);
        p.put("name", name);
        p.put("class", cls);
        p.put("file", "X.java");
        p.put("line", 1);
        return new GraphModel.Node(GraphModel.methodKey(fqn), GraphModel.METHOD, p, "method-declaration", List.of(ev()));
    }

    /** POST /checkout -> CheckoutService.checkout -> CartItemRepository.findById -USES(POSSIBLE)-> H2, POSTGRESQL. */
    static Path writeGraph(Path file) throws Exception {
        GraphStore.write(new GraphModel(writeGraphNodes(), writeGraphEdges(), 0, true, List.of()), file);
        return file;
    }

    static List<GraphModel.Node> writeGraphNodes() {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", "POST");
        ep.put("path", "/checkout");
        ep.put("handler", "shop.CheckoutService.checkout");
        ep.put("status", "KNOWN");
        List<GraphModel.Node> nodes = List.of(method("shop.CheckoutService", "checkout"), method("shop.CartItemRepository", "findById"),
                new GraphModel.Node(EP, GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev())),
                new GraphModel.Node("Datastore:H2", GraphModel.DATASTORE, Map.of("kind", "H2"), "library-call", List.of(ev())),
                new GraphModel.Node("Datastore:POSTGRESQL", GraphModel.DATASTORE, Map.of("kind", "POSTGRESQL"), "library-call", List.of(ev())));
        return nodes;
    }

    static List<Edge> writeGraphEdges() {
        return List.of(new Edge("HANDLED_BY", EP, SVC, null, "handler-mapping", List.of(ev())),
                new Edge("CALLS", SVC, REPO, Certainty.CERTAIN, "call", List.of(ev())),
                new Edge("USES", REPO, "Datastore:H2", Certainty.POSSIBLE, "repository", List.of(ev())),
                new Edge("USES", REPO, "Datastore:POSTGRESQL", Certainty.POSSIBLE, "repository", List.of(ev())));
    }

    static RunStore.RunData run(String id, double repoShare) {
        return new RunStore.RunData(id, "measure", EP, 50, 60.0, "2026-11-24T14:43:38.123Z", 0.02, 38, 2030, 743.7, 1453.5, 0,
                "2.33.1", 0.4, 0.04,
                List.of(new RunStore.Measured(REPO, 50, 6.1, 0.9, repoShare, 1900, false),
                        new RunStore.Measured(SVC, 1, 7.0, 0.3, 0.03, 38, true)),
                List.of(new RunStore.Observed("Datastore:POSTGRESQL", 52, 5.2, 0.78)),
                0.06, Map.of("INTERNAL", 0.05, "CLIENT", 0.01));
    }

    @BeforeEach
    void setUp() throws Exception {
        graph = writeGraph(tmp.resolve("g.rl"));
    }

    static List<List<Object>> q(Path file, String cypher) {
        try (Database db = Database.openReadOnly(file.toString()); Database.Connection c = db.connect()) {
            return c.query(cypher).rows();
        }
    }

    /** Every code-graph node and edge with all its properties (Run nodes and their edges left out). */
    static List<String> codeGraphSnapshot(Path file) {
        List<String> out = new ArrayList<>();
        for (List<Object> r : q(file, "MATCH (n) RETURN n")) {
            Node n = (Node) r.get(0);
            if (n.labels().contains(RunStore.RUN)) continue;
            out.add(n.labels() + " " + new TreeMap<>(n.properties()));
        }
        for (List<Object> r : q(file, "MATCH (a)-[e]->(b) RETURN a, e, b")) {
            Node a = (Node) r.get(0);
            if (a.labels().contains(RunStore.RUN)) continue;
            Relationship e = (Relationship) r.get(1);
            out.add(a.properties().get("key") + " -" + e.type() + new TreeMap<>(e.properties()) + "-> " + ((Node) r.get(2)).properties().get("key"));
        }
        out.sort(null);
        return out;
    }

    @Test
    void writesTheRunAndItsEdges() throws Exception {
        RunStore.write(graph, run("20261124-144338-4d7902", 0.12));
        List<List<Object>> runs = q(graph, "MATCH (r:Run) RETURN r");
        assertEquals(1, runs.size());
        Map<String, Object> p = ((Node) runs.get(0).get(0)).properties();
        assertEquals("20261124-144338-4d7902", p.get("id"));
        assertEquals("measure", p.get("kind"));
        assertEquals(50L, p.get("users"));
        assertEquals(38L, p.get("tracedRequests"));
        assertEquals(0.06, p.get("unmatchedShare"));
        assertEquals("{\"CLIENT\":0.01,\"INTERNAL\":0.05}", p.get("unmatchedByKind"));
        assertEquals(List.of(List.of(EP, 0.04)), q(graph, "MATCH (:Run)-[x:RAN_AGAINST]->(e:Endpoint) RETURN e.key, x.selfShare"));
        List<List<Object>> measured = q(graph, "MATCH (:Run)-[x:MEASURED]->(m:Method) RETURN m.key, x.callsPerRequest, x.selfShare, x.match, x.spanCount ORDER BY m.key");
        assertEquals(List.of(List.of(REPO, 50.0, 0.12, "exact", 1900L), List.of(SVC, 1.0, 0.03, "by-name", 38L)), measured);
        assertEquals(List.of(List.of("Datastore:POSTGRESQL", 52.0, 0.78)),
                q(graph, "MATCH (:Run)-[x:OBSERVED_DATASTORE]->(d:Datastore) RETURN d.key, x.callsPerRequest, x.selfShare"));
        assertEquals(List.of(), q(graph, "MATCH (:Run)-[x]->(d:Datastore {kind: 'H2'}) RETURN x"), "H2 stays untouched");
        JsonNode evidence = new ObjectMapper().readTree((String) q(graph, "MATCH (:Run)-[x:MEASURED]->(m:Method) RETURN x.evidence").get(0).get(0));
        assertEquals("angio-measured", evidence.get("rule").asText());
        assertEquals("20261124-144338-4d7902", evidence.get("runId").asText());
        assertEquals(38, evidence.get("samples").asInt());
        assertEquals(List.of(List.of(1L)), q(graph, "MATCH (i:GraphInfo) RETURN i.storeVersion"), "store version stays 1");
    }

    @Test
    void theRateLimitedCountIsStoredWhenKnown() throws Exception {
        RunStore.RunData known = run("20261124-144338-4d7902", 0.12);
        known = new RunStore.RunData(known.id(), known.kind(), known.endpointKey(), known.users(), known.durationSeconds(),
                known.startedAt(), known.sampleRatio(), known.tracedRequests(), known.requests(), known.avgMs(), known.p95Ms(),
                known.errors(), known.agentVersion(), known.endpointSelfMsPerRequest(), known.endpointSelfShare(), known.measured(),
                known.observed(), known.unmatchedShare(), known.unmatchedByKind(), known.pooled(), known.poolSize(),
                known.poolSizeSource(), 812L);
        RunStore.write(graph, known);
        RunStore.write(graph, run("20261124-144836-348ebd", 0.2));
        assertEquals(List.of(List.of("20261124-144338-4d7902", 812L), java.util.Arrays.asList("20261124-144836-348ebd", null)),
                q(graph, "MATCH (r:Run) RETURN r.id, r.rateLimited ORDER BY r.id"));
        List<?> runs = (List<?>) RunQueries.runs(graph).get("runs");
        assertEquals(812L, ((Map<?, ?>) runs.get(0)).get("rateLimited"));
        assertTrue(((String) RunQueries.runs(graph).get("summary")).contains(", 812 rate-limited"));
        Map<?, ?> run = (Map<?, ?>) RunQueries.hotspots(graph, "POST", "/checkout", "20261124-144338-4d7902").get("run");
        assertEquals(812L, run.get("rateLimited"));
    }

    @Test
    void theCodeGraphIsIdenticalBeforeAndAfter() throws Exception {
        List<String> before = codeGraphSnapshot(graph);
        RunStore.write(graph, run("20261124-144338-4d7902", 0.12));
        RunStore.write(graph, run("20261124-144836-348ebd", 0.2));
        assertEquals(before, codeGraphSnapshot(graph));
        assertTrue(before.size() > 8, "the snapshot sees nodes and edges");
    }

    @Test
    void remappingTheSameRunReplacesOnlyItsOwnEdges() throws Exception {
        RunStore.write(graph, run("20261124-144338-4d7902", 0.12));
        RunStore.write(graph, run("20261124-144836-348ebd", 0.2));
        RunStore.write(graph, run("20261124-144338-4d7902", 0.33));
        assertEquals(List.of(List.of(2L)), q(graph, "MATCH (r:Run) RETURN count(r)"));
        assertEquals(List.of(List.of(4L)), q(graph, "MATCH (:Run)-[x:MEASURED]->() RETURN count(x)"));
        assertEquals(List.of(List.of(2L)), q(graph, "MATCH (:Run)-[x:RAN_AGAINST]->() RETURN count(x)"));
        assertEquals(List.of(List.of(0.33)), q(graph, "MATCH (r:Run {id: '20261124-144338-4d7902'})-[x:MEASURED]->(m:Method {key: '" + REPO
                + "'}) RETURN x.selfShare"));
        assertEquals(List.of(List.of(0.2)), q(graph, "MATCH (r:Run {id: '20261124-144836-348ebd'})-[x:MEASURED]->(m:Method {key: '" + REPO
                + "'}) RETURN x.selfShare"), "the other run is untouched");
    }

    /** [SEC] Only folder names; anything shaped like a path, user or host is refused before writing. */
    @Test
    void noPathOrFreeTextReachesARun() throws Exception {
        byte[] before = Files.readAllBytes(graph);
        for (String id : List.of("C:\\Users\\me\\runs\\20261124-144338-4d7902", "/home/me/20261124-144338-4d7902", "../x",
                "20261124-144338-4d7902/users-050", "host.example.com")) {
            assertThrows(GraphStore.GraphStoreException.class, () -> RunStore.write(graph, run(id, 0.1)), id);
        }
        assertArrayEquals(before, Files.readAllBytes(graph));
        RunStore.write(graph, run("20261124-144338-4d7902-users-050", 0.1));
        for (List<Object> r : q(graph, "MATCH (r:Run) RETURN r")) {
            for (Object v : ((Node) r.get(0)).properties().values()) {
                if (v instanceof String s) {
                    assertFalse(s.contains("\\") || s.contains(":/") || s.startsWith("/") || s.contains(tmp.getFileName().toString()), s);
                }
            }
        }
    }

    @Test
    void askGivesTheSameAnswersAfterAMapping() throws Exception {
        Map<String, Object> trace = GraphQueries.ask(graph, "trace", List.of("POST", "/checkout"));
        Map<String, Object> uses = GraphQueries.ask(graph, "uses", List.of("POSTGRESQL"));
        Map<String, Object> aim = Map.of("aim", DyeAim.aim(graph, "POST", "/checkout").includeSetting());
        RunStore.write(graph, run("20261124-144338-4d7902", 0.12));
        assertEquals(trace, GraphQueries.ask(graph, "trace", List.of("POST", "/checkout")));
        assertEquals(uses, GraphQueries.ask(graph, "uses", List.of("POSTGRESQL")));
        assertEquals(aim, Map.of("aim", DyeAim.aim(graph, "POST", "/checkout").includeSetting()));
    }

    @Test
    void aGraphWithoutRunsStillAnswersEverything() throws Exception {
        assertFalse(((List<?>) GraphQueries.ask(graph, "trace", List.of("POST", "/checkout")).get("answers")).isEmpty());
        assertEquals(1, ((List<?>) GraphQueries.ask(graph, "uses", List.of("H2")).get("answers")).size());
        assertEquals(List.of(), GraphQueries.ask(graph, "needs", List.of("DB_URL")).get("answers"));
        assertEquals(List.of(), RunQueries.runs(graph).get("runs"));
        Map<String, Object> hot = RunQueries.hotspots(graph, "POST", "/checkout", null);
        assertNull(hot.get("run"));
        assertTrue(((String) hot.get("summary")).startsWith("No measured runs for POST /checkout"));
    }

    @Test
    void aFailedReplaceLeavesTheOriginalAndNoTempFile() throws Exception {
        byte[] before = Files.readAllBytes(graph);
        RunStore.WriteException e = assertThrows(RunStore.WriteException.class, () -> RunStore.write(graph, run("20261124-144338-4d7902", 0.1),
                (t, target) -> {
                    throw new FileSystemException(target.toString(), null, "The process cannot access the file");
                }));
        assertTrue(e.getMessage().contains("another program may have it open"), e.getMessage());
        assertTrue(e.getMessage().contains("The graph was not changed"), e.getMessage());
        assertFalse(e.getMessage().contains(tmp.toString()), "no path in the message");
        assertArrayEquals(before, Files.readAllBytes(graph));
        try (Stream<Path> s = Files.list(tmp)) {
            assertEquals(List.of("g.rl"), s.map(p -> p.getFileName().toString()).toList());
        }
    }

    /** On Windows a graph held open by another reader may block the replace; then nothing changes. */
    @Test
    void aGraphOpenElsewhereIsEitherReplacedOrLeftUntouched() throws Exception {
        byte[] before = Files.readAllBytes(graph);
        boolean blocked;
        try (Database held = Database.openReadOnly(graph.toString()); Database.Connection c = held.connect()) {
            c.query("MATCH (n) RETURN count(n)");
            try {
                RunStore.write(graph, run("20261124-144338-4d7902", 0.1));
                blocked = false;
            } catch (RunStore.WriteException e) {
                blocked = true;
                assertTrue(e.getMessage().contains("another program may have it open"), e.getMessage());
            }
        }
        if (blocked) {
            assertArrayEquals(before, Files.readAllBytes(graph));
            try (Stream<Path> s = Files.list(tmp)) {
                assertEquals(1, s.count(), "no temp file left");
            }
        }
        Assumptions.assumeTrue(blocked, "this platform allowed the replace while the graph was open");
    }

    @Test
    void catalogListsTheEndpointMethodsAndDatastores() throws Exception {
        var c = RunStore.catalog(graph, "post", "/checkout");
        assertEquals(EP, c.endpoint().key());
        assertEquals(2, c.methods().size());
        assertEquals(java.util.Set.of("H2", "POSTGRESQL"), c.datastoreKinds());
        assertThrows(DyeAim.AimException.class, () -> RunStore.catalog(graph, "GET", "/nope"));
    }
}
