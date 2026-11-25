package com.proofix.runner.graph.store;

import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The quickcart checkout as a small code graph, for tests of the committed sample run
 * ({@code src/test/resources/angio/sample-run}): POST /checkout -> CheckoutController.checkout ->
 * CheckoutService.checkout -> CartItemRepository.findById -USES(POSSIBLE)-> H2 and POSTGRESQL,
 * like the demo graph (later-list item 9).
 */
public final class SampleGraph {
    private SampleGraph() {}

    public static final String PKG = "com.quickcart.demo.";
    public static final String ENDPOINT = "Endpoint:POST /checkout";
    public static final String CONTROLLER = "Method:" + PKG + "CheckoutController.checkout(CheckoutRequest)";
    public static final String SERVICE = "Method:" + PKG + "CheckoutService.checkout(long)";
    public static final String FIND_BY_ID = "Method:" + PKG + "CartItemRepository.findById(..)";

    private static FactEvidence ev() {
        return new FactEvidence("r", "src/main/java/com/quickcart/demo/X.java", 1, "abc", "sha");
    }

    private static Node method(String key, String cls, String name) {
        Map<String, Object> p = new HashMap<>();
        p.put("fqn", key.substring("Method:".length()));
        p.put("name", name);
        p.put("class", PKG + cls);
        p.put("file", "src/main/java/com/quickcart/demo/" + cls + ".java");
        p.put("line", 1);
        return new Node(key, GraphModel.METHOD, p, "method-declaration", List.of(ev()));
    }

    public static final String POOL = "ConnectionPool:HikariCP";

    public static Path write(Path file) throws GraphStore.GraphStoreException {
        return write(file, false);
    }

    /** {@code pool}: also the HikariCP ConnectionPool node (default size 10) and its POOLS edges, as a 2B-1b-3 scan writes. */
    public static Path write(Path file, boolean pool) throws GraphStore.GraphStoreException {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", "POST");
        ep.put("path", "/checkout");
        ep.put("handler", PKG + "CheckoutController.checkout");
        ep.put("status", "KNOWN");
        List<Node> nodes = new java.util.ArrayList<>(List.of(method(CONTROLLER, "CheckoutController", "checkout"), method(SERVICE, "CheckoutService", "checkout"),
                method(FIND_BY_ID, "CartItemRepository", "findById"),
                new Node(ENDPOINT, GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev())),
                new Node("Datastore:H2", GraphModel.DATASTORE, Map.of("kind", "H2"), "library-call", List.of(ev())),
                new Node("Datastore:POSTGRESQL", GraphModel.DATASTORE, Map.of("kind", "POSTGRESQL"), "library-call", List.of(ev()))));
        List<Edge> edges = new java.util.ArrayList<>(List.of(new Edge("HANDLED_BY", ENDPOINT, CONTROLLER, null, "handler-mapping", List.of(ev())),
                new Edge("CALLS", CONTROLLER, SERVICE, Certainty.CERTAIN, "call", List.of(ev())),
                new Edge("CALLS", SERVICE, FIND_BY_ID, Certainty.CERTAIN, "call", List.of(ev())),
                new Edge("USES", FIND_BY_ID, "Datastore:H2", Certainty.POSSIBLE, "repository", List.of(ev())),
                new Edge("USES", FIND_BY_ID, "Datastore:POSTGRESQL", Certainty.POSSIBLE, "repository", List.of(ev()))));
        if (pool) {
            nodes.add(new Node(POOL, GraphModel.CONNECTION_POOL, Map.of("kind", "HikariCP", "maxSize", 10, "maxSizeSource", "default"),
                    "spring-boot-default-pool", List.of(ev())));
            edges.add(new Edge("POOLS", POOL, "Datastore:H2", Certainty.POSSIBLE, "pool-serves", List.of(ev())));
            edges.add(new Edge("POOLS", POOL, "Datastore:POSTGRESQL", Certainty.POSSIBLE, "pool-serves", List.of(ev())));
        }
        GraphStore.write(new GraphModel(nodes, edges, 0, true, List.of()), file);
        return file;
    }
}
