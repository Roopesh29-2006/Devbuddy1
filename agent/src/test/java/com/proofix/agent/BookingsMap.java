package com.proofix.agent;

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
 * A second app, unrelated to the demo: POST /bookings -> BookingController.create ->
 * BookingService.create -> SeatRepository.findById -USES-> Postgres (pooled, size 20). Its runs:
 * 18 database calls per request (17 from SeatRepository.findById), 45% of the time waiting for a
 * connection. Used to show nothing in the agent is tied to the demo.
 */
public final class BookingsMap {
    private BookingsMap() {}

    public static final String PAGE = "POST /bookings";
    public static final String ENDPOINT = "Endpoint:POST /bookings";
    public static final String CONTROLLER = "Method:travel.web.BookingController.create()";
    public static final String SERVICE = "Method:travel.BookingService.create()";
    public static final String SEATS = "Method:travel.SeatRepository.findById()";
    public static final String POSTGRES = "Datastore:POSTGRESQL";
    public static final String POOL = "ConnectionPool:HikariCP";
    public static final int TARGET_P95_MS = 600;

    public static Path write(Path file) throws Exception {
        Map<String, Object> pool = new HashMap<>();
        pool.put("kind", "HikariCP");
        pool.put("maxSize", 20);
        pool.put("maxSizeSource", "config");
        List<Node> nodes = List.of(
                TestMap.endpoint("POST", "/bookings", "travel.web.BookingController.create"),
                TestMap.method("travel.web.BookingController", "create"),
                TestMap.method("travel.BookingService", "create"),
                TestMap.method("travel.SeatRepository", "findById"),
                new Node(POSTGRES, GraphModel.DATASTORE, Map.of("kind", "POSTGRESQL"), "library-call", List.of(TestMap.ev())),
                new Node(POOL, GraphModel.CONNECTION_POOL, pool, "hikaricp-config", List.of(TestMap.ev())));
        List<Edge> edges = List.of(
                new Edge("HANDLED_BY", ENDPOINT, CONTROLLER, null, "handler-mapping", List.of(TestMap.ev())),
                new Edge("CALLS", CONTROLLER, SERVICE, Certainty.CERTAIN, "call", List.of(TestMap.ev())),
                new Edge("CALLS", SERVICE, SEATS, Certainty.CERTAIN, "call-repository", List.of(TestMap.ev())),
                new Edge("USES", SEATS, POSTGRES, Certainty.CERTAIN, "repository", List.of(TestMap.ev())),
                new Edge(GraphModel.POOLS, POOL, POSTGRES, Certainty.CERTAIN, "pool", List.of(TestMap.ev())));
        GraphStore.write(new GraphModel(nodes, edges, 0, true, List.of()), file);
        return file;
    }

    /** One mapped run at {@code users}: 18 database calls per request, 45% waiting for a connection. */
    public static RunStore.RunData run(String id, long users, double avgMs, double p95Ms) {
        double wait = avgMs * 0.45;
        return new RunStore.RunData(id, "stepup-level", ENDPOINT, users, 20.0, "2026-11-27T09:" + String.format("%02d", users % 60) + ":00Z",
                0.1, 150, 1500 * users, avgMs, p95Ms, 0, "2.33.1", 2.0, 0.02,
                List.of(new RunStore.Measured(SERVICE, 1, avgMs * 0.5, 1.0, 0.02, 150, false),
                        new RunStore.Measured(SEATS, 17, avgMs * 0.4, 2.0, 0.1, 2550, false)),
                List.of(new RunStore.Observed(POSTGRES, 18, avgMs * 0.3, 0.3)),
                0.05, Map.of("INTERNAL", 0.05),
                List.of(new RunStore.Pooled(POOL, 1, wait, wait, 0.45, 150)), 20L, "not overridden at start", 0L);
    }

    /** p95 by users for the step-up: 150 ms at 10, 320 at 25, 640 at 50, 1500 at 100. */
    public static long p95(int users) {
        return switch (users) {
            case 10 -> 150;
            case 25 -> 320;
            case 50 -> 640;
            default -> 15L * users;
        };
    }
}
