package com.proofix.runner.graph.store;

import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code GraphQueries.pages|pools|existingKeys}: the read-only lookups the chat agent uses. */
class GraphLookupsTest {

    @TempDir
    Path tmp;

    private Path graph;

    private static FactEvidence ev() {
        return new FactEvidence("r", "pom.xml", 1, "abc", "sha");
    }

    private static GraphModel.Node endpoint(String method, String path) {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", method);
        ep.put("path", path);
        ep.put("handler", "shop.C." + method.toLowerCase());
        ep.put("status", "KNOWN");
        return new GraphModel.Node("Endpoint:" + method + " " + path, GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev()));
    }

    @BeforeEach
    void setUp() throws Exception {
        List<GraphModel.Node> nodes = new ArrayList<>(RunStoreTest.writeGraphNodes());
        nodes.add(endpoint("GET", "/cart"));
        Map<String, Object> pool = new HashMap<>();
        pool.put("kind", "HikariCP");
        pool.put("maxSize", 10);
        pool.put("maxSizeSource", "default");
        nodes.add(new GraphModel.Node("ConnectionPool:HikariCP", GraphModel.CONNECTION_POOL, pool, "hikaricp-library-default", List.of(ev())));
        List<Edge> edges = new ArrayList<>(RunStoreTest.writeGraphEdges());
        edges.add(new Edge(GraphModel.POOLS, "ConnectionPool:HikariCP", "Datastore:POSTGRESQL", Certainty.POSSIBLE, "pool", List.of(ev())));
        edges.add(new Edge(GraphModel.POOLS, "ConnectionPool:HikariCP", "Datastore:H2", Certainty.POSSIBLE, "pool", List.of(ev())));
        graph = tmp.resolve("g.rl");
        GraphStore.write(new GraphModel(nodes, edges, 0, true, List.of()), graph);
    }

    @Test
    void pagesListsEveryEndpointByPath() throws Exception {
        Map<String, Object> out = GraphQueries.pages(graph);
        List<?> pages = (List<?>) out.get("pages");
        assertEquals(2, pages.size());
        assertEquals(Map.of("key", "Endpoint:GET /cart", "method", "GET", "path", "/cart", "handler", "shop.C.get", "status", "KNOWN"),
                pages.get(0));
        assertEquals("Endpoint:POST /checkout", ((Map<?, ?>) pages.get(1)).get("key"));
        assertEquals(true, ((Map<?, ?>) out.get("graph")).get("complete"));
    }

    @Test
    void poolsListsEachPoolWithTheDatabasesItServes() throws Exception {
        List<Map<String, Object>> pools = GraphQueries.pools(graph);
        assertEquals(1, pools.size());
        Map<String, Object> p = pools.get(0);
        assertEquals("ConnectionPool:HikariCP", p.get("key"));
        assertEquals(10L, p.get("maxSize"));
        assertEquals("default", p.get("maxSizeSource"));
        assertEquals(List.of(Map.of("kind", "H2", "certainty", "POSSIBLE"), Map.of("kind", "POSTGRESQL", "certainty", "POSSIBLE")),
                p.get("serves"));
    }

    @Test
    void existingKeysAnswersOnlyForKeysOnTheMap() throws Exception {
        assertEquals(Set.of("Endpoint:GET /cart", "Datastore:H2"),
                GraphQueries.existingKeys(graph, List.of("Endpoint:GET /cart", "Datastore:H2", "Method:nope()", "Run:x")));
        assertEquals(Set.of(), GraphQueries.existingKeys(graph, List.of()));
    }

    @Test
    void theLookupsNeverWriteTheGraph() throws Exception {
        byte[] before = Files.readAllBytes(graph);
        GraphQueries.pages(graph);
        GraphQueries.pools(graph);
        GraphQueries.existingKeys(graph, List.of("Datastore:H2"));
        assertArrayEquals(before, Files.readAllBytes(graph));
    }

    @Test
    void aMissingGraphIsAGraphStoreError() {
        assertThrows(GraphStore.GraphStoreException.class, () -> GraphQueries.pages(tmp.resolve("missing.rl")));
    }
}
