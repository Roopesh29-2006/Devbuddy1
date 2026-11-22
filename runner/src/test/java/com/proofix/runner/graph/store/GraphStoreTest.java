package com.proofix.runner.graph.store;

import ai.relatedb.Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphStoreTest {

    @TempDir
    Path tmp;

    static FactEvidence ev(String path, int line) {
        return new FactEvidence("r", path, line, "abc", "sha");
    }

    static Node method(String fqn, int line) {
        Map<String, Object> p = new HashMap<>();
        p.put("fqn", fqn);
        p.put("name", fqn.substring(fqn.lastIndexOf('.') + 1));
        p.put("class", "p.X");
        p.put("file", "X.java");
        p.put("line", line);
        return new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, p, "method-declaration", List.of(ev("X.java", line)));
    }

    static GraphModel model(boolean withCall) {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", "GET");
        ep.put("path", null);
        ep.put("handler", "p.X.a");
        ep.put("status", "UNRESOLVED");
        List<Node> nodes = List.of(method("p.X.a()", 3), method("p.X.b()", 4),
                new Node("Endpoint:GET null#X p.X.a", GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev("X.java", 2))),
                new Node("Datastore:REDIS", GraphModel.DATASTORE, Map.of("kind", "REDIS"), "library-call", List.of(ev("X.java", 5))));
        List<Edge> edges = new java.util.ArrayList<>(List.of(
                new Edge("HANDLED_BY", "Endpoint:GET null#X p.X.a", "Method:p.X.a()", null, "handler-mapping", List.of(ev("X.java", 2))),
                new Edge("USES", "Method:p.X.b()", "Datastore:REDIS", Certainty.CERTAIN, "redis-template", List.of(ev("X.java", 5)))));
        if (withCall) {
            edges.add(new Edge("CALLS", "Method:p.X.a()", "Method:p.X.b()", Certainty.POSSIBLE, "call-overload",
                    List.of(ev("X.java", 3))));
        }
        return new GraphModel(nodes, edges, 7, false, List.of());
    }

    static List<List<Object>> query(Path file, String cypher) {
        try (Database db = Database.openReadOnly(file.toString()); Database.Connection c = db.connect()) {
            return c.query(cypher).rows();
        }
    }

    @Test
    void writesNodesEdgesEvidenceAndInfo() throws Exception {
        Path g = tmp.resolve("graph.rl");
        GraphStore.write(model(true), g);
        assertEquals(List.of(List.of(2L)), query(g, "MATCH (m:Method) RETURN count(m)"));
        assertEquals(List.of(List.of("p.X.b()", 4L)),
                query(g, "MATCH (:Method {fqn: 'p.X.a()'})-[c:CALLS {certainty: 'POSSIBLE'}]->(b:Method) RETURN b.fqn, b.line"));
        List<List<Object>> ep = query(g, "MATCH (e:Endpoint) RETURN e.path, e.status, e.evidence, e.rule");
        assertEquals(null, ep.get(0).get(0));
        assertEquals("UNRESOLVED", ep.get(0).get(1));
        JsonNode evidence = new ObjectMapper().readTree((String) ep.get(0).get(2));
        assertEquals("X.java", evidence.get(0).get("path").asText());
        assertEquals(2, evidence.get(0).get("line").asInt());
        assertEquals(List.of("rule", "path", "line", "commitSha", "sha256"), fields(evidence.get(0)));
        assertEquals("endpoint-fact", ep.get(0).get(3));
        assertEquals(List.of(List.of(false, 7L, 4L, 3L)),
                query(g, "MATCH (i:GraphInfo) RETURN i.complete, i.unresolvedCalls, i.nodes, i.edges"));
    }

    @Test
    void eachWriteRebuildsTheGraphFromScratch() throws Exception {
        Path g = tmp.resolve("graph.rl");
        GraphStore.write(model(true), g);
        assertEquals(List.of(List.of(1L)), query(g, "MATCH ()-[c:CALLS]->() RETURN count(c)"));
        GraphStore.write(model(false), g);
        assertEquals(List.of(List.of(0L)), query(g, "MATCH ()-[c:CALLS]->() RETURN count(c)"));
        assertEquals(List.of(List.of(2L)), query(g, "MATCH (m:Method) RETURN count(m)"), "nothing duplicated");
    }

    @Test
    void aFailedWriteLeavesThePreviousGraphIntactAndNoTempFile() throws Exception {
        Path g = tmp.resolve("graph.rl");
        GraphStore.write(model(true), g);
        byte[] before = Files.readAllBytes(g);
        GraphStore.GraphStoreException e = assertThrows(GraphStore.GraphStoreException.class,
                () -> GraphStore.write(model(false), g, () -> {
                    throw new IllegalStateException("injected failure with secret text");
                }));
        assertEquals("graph could not be written", e.getMessage());
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(g)));
        assertEquals(List.of(List.of(1L)), query(g, "MATCH ()-[c:CALLS]->() RETURN count(c)"));
        try (Stream<Path> s = Files.list(tmp)) {
            assertEquals(List.of("graph.rl"), s.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void badTargetsAreRefused() {
        assertThrows(GraphStore.GraphStoreException.class, () -> GraphStore.write(model(true), tmp.resolve("missing/g.rl")));
        Path dir = tmp.resolve("dir.rl");
        assertTrue(dir.toFile().mkdir());
        assertThrows(GraphStore.GraphStoreException.class, () -> GraphStore.write(model(true), dir));
    }

    private static List<String> fields(JsonNode n) {
        List<String> out = new java.util.ArrayList<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }
}
