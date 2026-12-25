package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Against an in-process HTTP server on 127.0.0.1 (com.sun.net.httpserver). */
class LoadGeneratorTest {

    private HttpServer server;
    private String base;
    private final AtomicInteger hits = new AtomicInteger();
    private final ConcurrentLinkedQueue<String> bodies = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> methods = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        // 20 ms per request
        server.createContext("/slow", ex -> {
            hits.incrementAndGet();
            methods.add(ex.getRequestMethod());
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sleep(20);
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        // every third request fails with 500
        server.createContext("/flaky", ex -> {
            int n = hits.incrementAndGet();
            ex.sendResponseHeaders(n % 3 == 0 ? 500 : 200, -1);
            ex.close();
        });
        server.createContext("/redirect", ex -> {
            hits.incrementAndGet();
            ex.getResponseHeaders().add("Location", "http://example.com/");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private LoadGenerator.Spec spec(String path, int users, long durationMs) {
        return new LoadGenerator.Spec(base, "POST", path, "{\"cartId\":1}".getBytes(StandardCharsets.UTF_8), users,
                Duration.ofMillis(durationMs), Duration.ZERO);
    }

    @Test
    void measuresLatencyAndCountsEveryRequest() throws Exception {
        LoadGenerator.Result r = new LoadGenerator().run(spec("/slow", 5, 600));
        assertEquals(hits.get(), r.requests(), "every request the server saw is recorded");
        assertEquals(r.requests(), r.successes());
        assertEquals(0, r.errors());
        assertTrue(r.requests() >= 25, "5 closed-loop users x ~600/20 ms: " + r.requests());
        LatencyStats l = r.latency();
        assertTrue(l.p50Nanos() >= 20_000_000, "p50 at least the server delay: " + l.p50Nanos());
        assertTrue(l.avgNanos() >= 20_000_000 && l.avgNanos() < 500_000_000, "avg: " + l.avgNanos());
        assertTrue(l.p50Nanos() <= l.p95Nanos() && l.p95Nanos() <= l.maxNanos());
        assertTrue(r.requestsPerSecond() > 0);
        assertFalse(r.stoppedAtRequestCap());
        assertTrue(methods.stream().allMatch("POST"::equals));
        assertTrue(bodies.stream().allMatch("{\"cartId\":1}"::equals));
    }

    @Test
    void countsErrorsByStatus() throws Exception {
        LoadGenerator.Result r = new LoadGenerator().run(spec("/flaky", 3, 300));
        assertEquals(hits.get(), r.requests());
        assertEquals(hits.get() / 3, r.errors());
        assertEquals(r.requests() - r.errors(), r.successes());
        assertEquals(java.util.Map.of("500", r.errors()), r.errorsByKind());
    }

    @Test
    void redirectsAreNotFollowedAndCountAsErrors() throws Exception {
        LoadGenerator.Result r = new LoadGenerator().run(spec("/redirect", 1, 100));
        assertTrue(r.requests() > 0);
        assertEquals(r.requests(), r.errors());
        assertEquals(List.of("302"), List.copyOf(r.errorsByKind().keySet()));
    }

    @Test
    void connectionFailuresAreIoErrors() throws Exception {
        server.stop(0);
        // 1 s, not 200 ms: in a cold JVM, building the HTTP client and the first virtual threads can take longer than
        // 200 ms of the run's time, and then no request starts at all (refused connects themselves take a few ms)
        LoadGenerator.Result r = new LoadGenerator().run(spec("/slow", 1, 1000));
        assertTrue(r.requests() > 0);
        assertEquals(r.requests(), r.errorsByKind().get("io-error"));
    }

    @Test
    void stopsAtTheRequestCap() throws Exception {
        LoadGenerator.Result r = new LoadGenerator(10).run(spec("/flaky", 4, 5_000));
        assertEquals(10, r.requests());
        assertTrue(r.stoppedAtRequestCap());
        assertTrue(r.elapsedNanos() < 4_000_000_000L, "stopped early");
    }

    @Test
    void rampUpStartsUsersLater() throws Exception {
        LoadGenerator.Result r = new LoadGenerator().run(new LoadGenerator.Spec(base, "GET", "/slow", null, 4,
                Duration.ofMillis(400), Duration.ofMillis(400)));
        // the last user starts at 300 ms, so far fewer requests than 4 users x 400/20
        assertTrue(r.requests() > 0 && r.requests() < 60, "requests: " + r.requests());
        assertTrue(bodies.stream().allMatch(String::isEmpty));
    }

    @Test
    void capsAreEnforced() {
        LoadGenerator g = new LoadGenerator();
        AngioException users = assertThrows(AngioException.class, () -> g.run(spec("/slow", LoadGenerator.MAX_USERS + 1, 100)));
        assertEquals("users must be between 1 and 200 (got 201)", users.getMessage());
        assertThrows(AngioException.class, () -> g.run(spec("/slow", 0, 100)));
        AngioException dur = assertThrows(AngioException.class,
                () -> g.run(spec("/slow", 1, LoadGenerator.MAX_DURATION.toMillis() + 1)));
        assertEquals("duration must be more than 0 and at most 5 minutes", dur.getMessage());
        assertThrows(AngioException.class, () -> g.run(spec("/slow", 1, 0)));
        AngioException ramp = assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(base, "GET", "/slow",
                null, 1, Duration.ofSeconds(1), Duration.ofSeconds(2))));
        assertEquals("ramp-up must be between 0 and the duration", ramp.getMessage());
        assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(base, "GET", "/slow",
                new byte[LoadGenerator.MAX_BODY_BYTES + 1], 1, Duration.ofSeconds(1), null)));
        assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(base, "TRACE", "/slow", null, 1,
                Duration.ofSeconds(1), null)));
        assertEquals(0, hits.get(), "nothing was sent");
    }

    @Test
    void nonLoopbackTargetsAreRefusedBeforeSending() {
        LoadGenerator g = new LoadGenerator();
        for (String url : List.of("http://example.com", "http://192.168.1.10:8080")) {
            AngioException e = assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(url, "GET", "/", null,
                    1, Duration.ofSeconds(1), null)));
            assertTrue(e.getMessage().startsWith("refused:"), e.getMessage());
        }
    }

    @Test
    void baseUrlMustNotCarryAPathAndPathMustBeLocal() {
        LoadGenerator g = new LoadGenerator();
        assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(base + "/api", "GET", "/slow", null, 1,
                Duration.ofSeconds(1), null)));
        assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(base, "GET", "//example.com/x", null, 1,
                Duration.ofSeconds(1), null)));
        assertThrows(AngioException.class, () -> g.run(new LoadGenerator.Spec(base, "GET", "slow", null, 1,
                Duration.ofSeconds(1), null)));
        assertEquals(0, hits.get());
    }

    /** An address is sent as it was given: a "?" begins the query, and "%20" isn't encoded a second time. */
    @Test
    void anAddressIsSentAsItIs() throws Exception {
        String[][] cases = {{"/owners?lastName=&page=2", "/owners?lastName=&page=2"}, {"/tags/a%20b", "/tags/a%20b"}, {"/a b/{id}", "/a%20b/%7Bid%7D"}};
        for (String[] c : cases) {
            java.net.URI u = LoadGenerator.validate(new LoadGenerator.Spec("http://127.0.0.1:81", "GET", c[0], null, 1, java.time.Duration.ofSeconds(1), java.time.Duration.ZERO));
            org.junit.jupiter.api.Assertions.assertEquals("http://127.0.0.1:81" + c[1], u.toString());
        }
    }
}
