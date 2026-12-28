package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLongArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The open-model generator on a local stub: hits the intended rate; latency counts from the intended send time. */
class RateLoadGeneratorTest {

    HttpServer server;
    VerifiedTarget target;
    static final RateLoadGenerator.Caps CAPS = new RateLoadGenerator.Caps(2000, Duration.ofSeconds(60), 0.20, 2);

    void start(boolean singleThread, long serviceMillis) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1000);
        server.setExecutor(singleThread ? Executors.newSingleThreadExecutor() : Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            x.getRequestBody().readAllBytes();
            String p = x.getRequestURI().getPath();
            if (serviceMillis > 0) {
                try {
                    Thread.sleep(serviceMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int st = p.startsWith("/bad") ? 500 : p.startsWith("/missing") ? 404 : p.startsWith("/limited") ? 429 : 200;
            x.sendResponseHeaders(st, -1);
            x.close();
        });
        server.start();
        target = VerifiedTarget.loopback("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    RateLoadGenerator.Page page(String path) throws AngioException {
        return RateLoadGenerator.Page.of(target, "GET " + path, "GET", path, null, null);
    }

    RateLoadGenerator gen() {
        return new RateLoadGenerator(RequestAuth.none(), Duration.ofSeconds(5), Duration.ofSeconds(3));
    }

    @Test
    void hitsTheIntendedRateWithinTolerance() throws Exception {
        start(false, 0);
        RateLoadGenerator.LevelResult r = gen().run(List.of(page("/a"), page("/b")),
                new RateLoadGenerator.LevelSpec(200, Duration.ofSeconds(3)), CAPS, null);
        assertEquals(600, r.scheduled());
        assertEquals(600, r.sent());
        assertTrue(Math.abs(r.sentRate() - 200) < 10, "sent rate " + r.sentRate());
        assertTrue(Math.abs(r.throughput() - 200) < 20, "throughput " + r.throughput());
        assertEquals(0, r.errorCount());
        assertEquals(2, r.pages().size());
        assertEquals(300, r.pages().get(0).sent());
        assertTrue(r.health().lagP99Ms() < RateLoadGenerator.LAG_P99_LIMIT_MS, "lag " + r.health().lagP99Ms());
    }

    @Test
    void latencyCountsFromTheIntendedTimeSoQueueingIsNotHidden() throws Exception {
        // one server thread, 50 ms per request: capacity 20/s; sending 40/s builds a queue
        start(true, 50);
        RateLoadGenerator.LevelResult r = gen().run(List.of(page("/a")),
                new RateLoadGenerator.LevelSpec(40, Duration.ofSeconds(3)), CAPS, null);
        assertTrue(r.p95Nanos() > 10 * 50_000_000L, "p95 " + r.p95Nanos() / 1e6 + " ms must show the queue, not 50 ms");
        assertTrue(r.throughput() < 26, "throughput " + r.throughput() + " stays near the server's 20/s");
        assertTrue(Math.abs(r.sentRate() - 40) < 3, "the generator kept sending at 40/s: " + r.sentRate());
    }

    @Test
    void errorsAreCountedByType() throws Exception {
        start(false, 0);
        RateLoadGenerator.LevelResult r = gen().run(List.of(page("/ok"), page("/bad"), page("/missing"), page("/limited")),
                new RateLoadGenerator.LevelSpec(100, Duration.ofSeconds(2)), new RateLoadGenerator.Caps(2000, Duration.ofSeconds(60), 0.9, 5), null);
        assertEquals(50, r.errors().get("5xx"));
        assertEquals(50, r.errors().get("4xx"));
        assertEquals(50, r.rateLimited());
        assertEquals(0, r.errors().get("timeout"));
        assertEquals(0, r.errors().get("connection"));
        assertEquals(50, r.ok());
        assertTrue(Math.abs(r.errorShare() - 100.0 / 150) < 1e-9);
    }

    @Test
    void connectionErrorsAreTheirOwnType() throws Exception {
        start(false, 0);
        server.stop(0);
        RateLoadGenerator.LevelResult r = gen().run(List.of(page("/a")),
                new RateLoadGenerator.LevelSpec(20, Duration.ofSeconds(1)), new RateLoadGenerator.Caps(2000, Duration.ofSeconds(60), 0.99, 60), null);
        assertEquals(20, r.errors().get("connection"));
        server = null;
    }

    @Test
    void stopsWhenErrorsStayHigh() throws Exception {
        start(false, 0);
        long t = System.nanoTime();
        RateLoadGenerator.LevelResult r = gen().run(List.of(page("/bad")),
                new RateLoadGenerator.LevelSpec(50, Duration.ofSeconds(20)), CAPS, null);
        assertNotNull(r.stopReason());
        assertTrue(r.stopReason().contains("20%"), r.stopReason());
        assertTrue(System.nanoTime() - t < 10_000_000_000L, "stopped well before 20 s");
        assertTrue(r.sent() < 20 * 50);
    }

    @Test
    void capsAreEnforced() throws Exception {
        start(false, 0);
        RateLoadGenerator.Page p = page("/a");
        assertThrows(AngioException.class, () -> gen().run(List.of(p), new RateLoadGenerator.LevelSpec(2001, Duration.ofSeconds(1)), CAPS, null));
        assertThrows(AngioException.class, () -> gen().run(List.of(p), new RateLoadGenerator.LevelSpec(10, Duration.ofSeconds(61)), CAPS, null));
        assertThrows(AngioException.class, () -> RateLoadGenerator.Page.of(target, "x", "TRACE", "/a", null, null));
    }

    @Test
    void aLateGeneratorLabelsTheLevelLimitedByTheTestMachine() throws Exception {
        start(false, 0);
        int n = 100;
        AtomicLongArray lat = new AtomicLongArray(n);
        int[] st = new int[n];
        long[] lag = new long[n];
        for (int i = 0; i < n; i++) {
            lat.set(i, 5_000_000);
            st[i] = 200;
            lag[i] = 50_000_000; // every request left 50 ms late
        }
        RateLoadGenerator.LevelResult r = RateLoadGenerator.result(List.of(page("/a")), new RateLoadGenerator.LevelSpec(100, Duration.ofSeconds(1)),
                10_000_000, n, n, lat, st, lag, 1_000_000_000L, 1_000_000_000L, 0.1, 0.5, null, 0, Duration.ofSeconds(1));
        assertTrue(r.health().limited());
        assertTrue(r.health().why().contains("late"));
        for (int i = 0; i < n; i++) lag[i] = 1_000_000;
        r = RateLoadGenerator.result(List.of(page("/a")), new RateLoadGenerator.LevelSpec(100, Duration.ofSeconds(1)),
                10_000_000, n, n, lat, st, lag, 1_000_000_000L, 1_000_000_000L, 0.95, 0.5, null, 0, Duration.ofSeconds(1));
        assertTrue(r.health().why().contains("CPU"));
        r = RateLoadGenerator.result(List.of(page("/a")), new RateLoadGenerator.LevelSpec(100, Duration.ofSeconds(1)),
                10_000_000, n, n, lat, st, lag, 1_000_000_000L, 1_000_000_000L, 0.1, 0.5, null, 0, Duration.ofSeconds(1));
        assertFalse(r.health().limited());
    }

    /** In a program of its own: the first level used to leave 120 to 315 ms late there, before the client was even built. */
    @Test
    void theFirstLevelOfAFreshProgramIsNotLateAndTheAppSeesOnlyItsRequests() throws Exception {
        Process p = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), Fresh.class.getName()).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
        assertEquals(0, p.waitFor(), said);
        String[] last = said.substring(said.lastIndexOf("lag ")).split(" ");
        assertTrue(Double.parseDouble(last[1]) < RateLoadGenerator.LAG_P99_LIMIT_MS, said);
        assertEquals("100", last[3], "no extra request for the app: " + said);
    }

    static final class Fresh {
        public static void main(String[] args) throws Exception {
            java.util.concurrent.atomic.AtomicInteger seen = new java.util.concurrent.atomic.AtomicInteger();
            HttpServer app = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
            app.createContext("/", x -> {
                seen.incrementAndGet();
                x.sendResponseHeaders(200, -1);
                x.close();
            });
            app.start();
            VerifiedTarget t = VerifiedTarget.loopback("http://127.0.0.1:" + app.getAddress().getPort());
            RateLoadGenerator.LevelResult r = new RateLoadGenerator(RequestAuth.none()).run(List.of(RateLoadGenerator.Page.of(t, "a", "GET", "/a", null, null)),
                    new RateLoadGenerator.LevelSpec(50, Duration.ofSeconds(2)), CAPS, null);
            System.out.println("lag " + r.health().lagP99Ms() + " seen " + seen.get());
            System.exit(0);
        }
    }
}
