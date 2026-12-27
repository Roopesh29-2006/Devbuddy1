package com.proofix.runner.angio;

import com.proofix.runner.facts.model.FactEvidence;
import com.proofix.runner.graph.Certainty;
import com.proofix.runner.graph.GraphModel;
import com.proofix.runner.graph.GraphModel.Edge;
import com.proofix.runner.graph.GraphModel.Node;
import com.proofix.runner.graph.store.DyeAim;
import com.proofix.runner.graph.store.GraphStore;
import com.proofix.runner.graph.store.RunQueries;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The step-up the CLI and the chat agent share, with its listener, against a stub app on 127.0.0.1. */
class StepUpRunTest {

    @TempDir
    Path tmp;

    private Path graph;
    private AngioPaths paths;
    private HttpServer server;
    private String base;
    private final AtomicInteger hits = new AtomicInteger();
    private static final LiveSettings.Runtime RT = new LiveSettings.Runtime(1.0, "test", null, "unknown", null, List.of());

    private static FactEvidence ev() {
        return new FactEvidence("r", "X.java", 1, "abc", "sha");
    }

    private static Node method(String cls, String name) {
        Map<String, Object> p = new HashMap<>();
        String fqn = cls + "." + name + "()";
        p.put("fqn", fqn);
        p.put("name", name);
        p.put("class", cls);
        p.put("file", "X.java");
        p.put("line", 1);
        return new Node(GraphModel.methodKey(fqn), GraphModel.METHOD, p, "method-declaration", List.of(ev()));
    }

    /**
     * A level's clock runs while its HTTP client is built. The first client of a process takes over half a second, seconds on a
     * busy computer: longer than these short levels, so no request was sent and the run ended early with "no request finished".
     */
    @BeforeAll
    static void theFirstClientIsSlow() {
        java.net.http.HttpClient.newHttpClient().close();
    }

    @BeforeEach
    void setUp() throws Exception {
        Map<String, Object> ep = new HashMap<>();
        ep.put("method", "POST");
        ep.put("path", "/checkout");
        ep.put("handler", "shop.C.checkout");
        ep.put("status", "KNOWN");
        Node handler = method("shop.C", "checkout");
        Node e = new Node("Endpoint:POST /checkout", GraphModel.ENDPOINT, ep, "endpoint-fact", List.of(ev()));
        graph = tmp.resolve("g.rl");
        GraphStore.write(new GraphModel(List.of(handler, e), List.of(
                new Edge("HANDLED_BY", e.key(), handler.key(), null, "handler-mapping", List.of(ev()))),
                0, true, List.of()), graph);
        paths = new AngioPaths(tmp.resolve("data"));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/checkout", ex -> {
            ex.getRequestBody().readAllBytes();
            appendTrace(hits.incrementAndGet());
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /** Stands in for the agent: one SERVER span per request. */
    private synchronized void appendTrace(int n) {
        long now = System.currentTimeMillis() * 1_000_000L;
        String srv = "{\"traceId\":\"" + String.format("%032x", n) + "\",\"kind\":2,\"startTimeUnixNano\":\"" + now
                + "\",\"endTimeUnixNano\":\"" + (now + 1000) + "\",\"attributes\":[{\"key\":\"http.request.method\","
                + "\"value\":{\"stringValue\":\"POST\"}},{\"key\":\"http.route\",\"value\":{\"stringValue\":\"/checkout\"}}]}";
        try {
            Files.createDirectories(paths.live());
            Files.writeString(paths.liveTraces(), "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[" + srv + "]}]}]}\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private StepUpRun.Request request(List<Integer> levels, String baseUrl, String path, long warmupMs) {
        return new StepUpRun.Request(graph, baseUrl, "POST", path, "{}".getBytes(), levels, Duration.ofMillis(1000),
                Duration.ofMillis(warmupMs), Duration.ZERO);
    }

    @Test
    void theListenerSeesEveryStepAndGetsTheMappedRunIds() throws Exception {
        List<String> events = new ArrayList<>();
        StepUpRun.Result r = StepUpRun.run(StepUpRun.prepare(request(List.of(1, 2), base, "/checkout", 200)), paths, RT,
                new StepUpRun.Listener() {
                    @Override
                    public void warmup(int users, Duration d) {
                        events.add("warmup " + users);
                    }

                    @Override
                    public boolean beforeLevel(int users, Duration d) {
                        events.add("before " + users + " " + d.toMillis());
                        return true;
                    }

                    @Override
                    public void levelDone(StepUp.Level level, String folder, String runId, String reason) {
                        events.add("done " + level.users() + " " + folder + " " + (runId != null) + " " + reason);
                    }
                });
        assertEquals(List.of("warmup 1", "before 1 1000", "done 1 users-001 true null", "before 2 1000", "done 2 users-002 true null"),
                events);
        String folder = r.folder().getFileName().toString();
        assertEquals(List.of(folder + "-users-001", folder + "-users-002"), r.runIds());
        assertEquals(List.of(), r.notRunByCaller());
        List<?> runs = (List<?>) RunQueries.runs(graph).get("runs");
        assertEquals(2, runs.size());
        assertEquals(r.runIds().get(0), ((Map<?, ?>) runs.get(0)).get("id"), "the run ids are the ids on the graph");
        assertTrue(Files.isRegularFile(r.folder().resolve("stepup-summary.json")));
        assertTrue(r.text().startsWith("Step-up test on checkout"), r.text());
    }

    @Test
    void aListenerSayingNoSkipsThatLevelAndTheRest() throws Exception {
        StepUpRun.Result r = StepUpRun.run(StepUpRun.prepare(request(List.of(1, 2, 3), base, "/checkout", 0)), paths, RT,
                new StepUpRun.Listener() {
                    @Override
                    public boolean beforeLevel(int users, Duration d) {
                        return users < 2;
                    }
                });
        assertEquals(1, r.levels().size());
        assertEquals(List.of(2, 3), r.notRunByCaller());
        assertFalse(Files.exists(r.folder().resolve("users-002")));
        assertTrue(Files.isRegularFile(r.folder().resolve("stepup-summary.json")));
    }

    @Test
    void prepareRefusesBeforeAnyRequest() {
        assertThrows(AngioException.class, () -> StepUpRun.prepare(request(List.of(25, 10), base, "/checkout", 0)));
        assertThrows(AngioException.class, () -> StepUpRun.prepare(request(List.of(10, 201), base, "/checkout", 0)));
        assertThrows(AngioException.class, () -> StepUpRun.prepare(request(List.of(10), "http://10.0.0.1:8080", "/checkout", 0)));
        assertThrows(AngioException.class, () -> StepUpRun.prepare(request(List.of(10), base, "/orders/{id}", 0)));
        assertThrows(DyeAim.AimException.class, () -> StepUpRun.prepare(request(List.of(10), base, "/nope", 0)));
        assertEquals(0, hits.get());
        assertFalse(Files.exists(paths.stepups()));
    }
}
