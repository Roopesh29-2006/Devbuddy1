package com.proofix.agent;

import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunStore;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A small code map written with the runner's own GraphStore and RunStore:
 * POST /checkout -> CheckoutController.checkout -> CheckoutService.checkout -> CartItemRepository.findById
 * -USES-> Postgres (pooled by the connection pool, size 10 by default); CheckoutService NEEDS
 * PAYMENT_URL; GET /cart -> CartController.view. One mapped run of POST /checkout at 50 users
 * with 812 rate-limited answers.
 */
public final class TestMap {
    private TestMap() {}

    public static final String CHECKOUT = "Endpoint:POST /checkout";
    public static final String CART = "Endpoint:GET /cart";
    public static final String CONTROLLER = "Method:shop.web.CheckoutController.checkout()";
    public static final String SERVICE = "Method:shop.CheckoutService.checkout()";
    public static final String REPO = "Method:shop.CartItemRepository.findById()";
    public static final String CART_VIEW = "Method:shop.web.CartController.view()";
    public static final String POSTGRES = "Datastore:POSTGRESQL";
    public static final String POOL = "ConnectionPool:HikariCP";
    public static final String SETTING = "Setting:PAYMENT_URL";
    public static final String RUN = "20261125-101500-abc123";
    /** The file name every evidence entry cites; tool results must never contain it. */
    public static final String EVIDENCE_FILE = "src/main/java/shop/CheckoutService.java";

    static FactEvidence ev() {
        return new FactEvidence("r", EVIDENCE_FILE, 12, "abc", "sha256-of-file");
    }

    static Node method(String cls, String name) {
        Map<String, Object> p = new HashMap<>();
        String fqn = cls + "." + name + "()";
        p.put("fqn", fqn);
        p.put("name", name);
        p.put("class", cls);
        p.put("file", EVIDENCE_FILE);
        p.put("line", 12);
        return new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, p, "method-declaration", List.of(ev()));
    }

    static Node endpoint(String method, String path, String handler) {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", method);
        ep.put("path", path);
        ep.put("handler", handler);
        ep.put("status", "KNOWN");
        return new Node("Endpoint:" + method + " " + path, GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev()));
    }

    /** Writes the map (no runs) to {@code file}. */
    public static Path write(Path file) throws Exception {
        Map<String, Object> pool = new HashMap<>();
        pool.put("kind", "HikariCP");
        pool.put("maxSize", 10);
        pool.put("maxSizeSource", "default");
        List<Node> nodes = List.of(
                endpoint("POST", "/checkout", "shop.web.CheckoutController.checkout"),
                endpoint("GET", "/cart", "shop.web.CartController.view"),
                method("shop.web.CheckoutController", "checkout"),
                method("shop.CheckoutService", "checkout"),
                method("shop.CartItemRepository", "findById"),
                method("shop.web.CartController", "view"),
                new Node(POSTGRES, GraphModel.DATASTORE, Map.of("kind", "POSTGRESQL"), "library-call", List.of(ev())),
                new Node(POOL, GraphModel.CONNECTION_POOL, pool, "hikaricp-library-default", List.of(ev())),
                new Node(SETTING, GraphModel.SETTING, Map.of("name", "PAYMENT_URL"), "env-var-fact", List.of(ev())));
        List<Edge> edges = List.of(
                new Edge("HANDLED_BY", CHECKOUT, CONTROLLER, null, "handler-mapping", List.of(ev())),
                new Edge("HANDLED_BY", CART, CART_VIEW, null, "handler-mapping", List.of(ev())),
                new Edge("CALLS", CONTROLLER, SERVICE, Certainty.CERTAIN, "call", List.of(ev())),
                new Edge("CALLS", SERVICE, REPO, Certainty.CERTAIN, "call-repository", List.of(ev())),
                new Edge("USES", REPO, POSTGRES, Certainty.CERTAIN, "repository", List.of(ev())),
                new Edge("NEEDS", SERVICE, SETTING, null, "value-env", List.of(ev())),
                new Edge(GraphModel.POOLS, POOL, POSTGRES, Certainty.CERTAIN, "pool", List.of(ev())));
        GraphStore.write(new GraphModel(nodes, edges, 0, true, List.of()), file);
        return file;
    }

    /**
     * A run shaped like the real one of 26 Nov at {@code users}: about 53 database calls per
     * checkout (50 from CartItemRepository.findById), 89.7% of the time waiting for a database
     * connection (pool of 10), little unexplained time.
     */
    public static RunStore.RunData nightRun(String id, long users, double avgMs, double p95Ms) {
        double wait = avgMs * 0.897;
        return new RunStore.RunData(id, "stepup-level", CHECKOUT, users, 20.0, "2026-11-26T20:" + String.format("%02d", users % 60) + ":00Z",
                0.1, 200, 2000 * users, avgMs, p95Ms, 0, "2.33.1", 1.0, 0.01,
                List.of(new RunStore.Measured(SERVICE, 1, avgMs * 0.1, 0.8, 0.01, 200, false),
                        new RunStore.Measured(REPO, 50, avgMs * 0.09, 3.0, 0.05, 10000, false)),
                List.of(new RunStore.Observed(POSTGRES, 52.6, avgMs * 0.08, 0.08)),
                0.01, Map.of("INTERNAL", 0.01),
                List.of(new RunStore.Pooled(POOL, 1, wait, wait, 0.897, 200)), 10L, "not overridden at start", 0L);
    }

    /** Adds one run to an existing map. */
    public static void addRun(Path file, RunStore.RunData run) throws Exception {
        RunStore.write(file, run);
    }

    /** Writes the map and the one run. */
    public static Path writeWithRun(Path file) throws Exception {
        write(file);
        RunStore.write(file, savedRun(RUN, "measure", 50));
        return file;
    }

    /** A step-up level of this chat with the saved run's numbers (as a fresh step-up would put on the map). */
    public static RunStore.RunData freshLevel(String id, long users) {
        return savedRun(id, "stepup-level", users);
    }

    private static RunStore.RunData savedRun(String id, String kind, long users) {
        return new RunStore.RunData(id, kind, CHECKOUT, users, 30.0, "2026-11-25T10:15:00Z", 0.1, 329, 3290,
                420.0, 499.0, 0, "2.33.1", 2.8, 0.007,
                List.of(new RunStore.Measured(SERVICE, 1, 80.0, 1.2, 0.003, 329, false),
                        new RunStore.Measured(REPO, 50, 70.0, 3.0, 0.007, 16450, false)),
                List.of(new RunStore.Observed(POSTGRES, 53, 77.0, 0.18)),
                0.01, Map.of("INTERNAL", 0.01),
                List.of(new RunStore.Pooled(POOL, 1, 333.0, 333.0, 0.8, 329)), null, "not overridden at start", 812L);
    }
}
