package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The load generator's numbers so far, about once a second, while a run lasts; the final result is unchanged. */
class LoadProgressTest {

    private HttpServer server;
    private String base;
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mixed", ex -> { // every fifth request: 404; every seventh: 429 (the limiter)
            int n = hits.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(n % 7 == 0 ? 429 : n % 5 == 0 ? 404 : 200, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void snapshotsComeAboutEverySecondAndTheResultIsTheSame() throws Exception {
        List<LoadGenerator.Snapshot> seen = new CopyOnWriteArrayList<>();
        LoadGenerator.Spec spec = new LoadGenerator.Spec(base, "GET", "/mixed", null, 3, Duration.ofMillis(3500), Duration.ZERO);
        LoadGenerator.Result r = new LoadGenerator().run(spec, seen::add);
        assertTrue(seen.size() >= 2 && seen.size() <= 4, "about one a second over 3.5 s: " + seen.size());
        long last = 0;
        for (LoadGenerator.Snapshot s : seen) {
            assertEquals(3, s.users());
            assertTrue(s.requests() >= last, "never goes down");
            last = s.requests();
            assertTrue(s.elapsedMillis() >= 900, "after the first second: " + s.elapsedMillis());
        }
        LoadGenerator.Snapshot end = seen.get(seen.size() - 1);
        assertTrue(end.requests() > 0 && end.requests() <= r.requests(), end + " vs " + r.requests());
        assertTrue(end.errors() > 0, "404s count as errors so far, as in the result");
        assertTrue(end.rateLimited() > 0, "429s are rate-limited so far, as in the result");
        assertTrue(end.avgMs() > 0 && end.p95Ms() >= end.avgMs() * 0.5, end.toString());
        // the final result keeps its own exact rules
        assertEquals(r.requests(), r.successes() + r.errors() + r.rateLimited());
        assertTrue(r.errorsByKind().containsKey("404"));
        assertTrue(r.rateLimitedByKind().containsKey("429"));
    }

    @Test
    void aFailingListenerNeitherStopsNorChangesTheRun() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        LoadGenerator.Spec spec = new LoadGenerator.Spec(base, "GET", "/mixed", null, 2, Duration.ofMillis(2300), Duration.ZERO);
        LoadGenerator.Result r = new LoadGenerator().run(spec, s -> {
            calls.incrementAndGet();
            throw new IllegalStateException("the listener broke");
        });
        assertTrue(calls.get() >= 2, "it keeps being called: " + calls.get());
        assertTrue(r.requests() > 0);
    }

    @Test
    void withoutAListenerNoProgressThreadIsLeft() throws Exception {
        new LoadGenerator().run(new LoadGenerator.Spec(base, "GET", "/mixed", null, 1, Duration.ofMillis(300), Duration.ZERO));
        assertFalse(Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals("load-progress") && t.isAlive()));
    }

    @Test
    void theLiveP95IsWithinItsBucketOfTheExactOne() {
        LoadGenerator.Live live = new LoadGenerator.Live();
        long[] nanos = new long[1000];
        for (int i = 0; i < 1000; i++) {
            nanos[i] = (i + 1) * 1_000_000L; // 1 ms .. 1000 ms
            live.record(nanos[i], 200);
        }
        live.record(5_000_000_000L, 429); // rate-limited: counted, never timed
        double exact = LatencyStats.of(nanos).p95Nanos() / 1e6;
        double approx = live.percentileMs(0.95);
        assertTrue(approx >= exact && approx <= exact * LoadGenerator.Live.BASE * 1.001, approx + " vs exact " + exact);
        LoadGenerator.Snapshot s = live.snapshot(10, 2_000_000_000L);
        assertEquals(1001, s.requests());
        assertEquals(1, s.rateLimited());
        assertEquals(0, s.errors());
        assertEquals(500.5, s.avgMs(), 0.001);
        assertEquals(500, s.p50Ms(), 25.5);
        assertEquals(990, s.p99Ms(), 50);
        assertEquals(2000, s.elapsedMillis());
    }

    @Test
    void bucketsCoverTheWholeRange() {
        assertEquals(0, LoadGenerator.Live.bucket(0));
        assertEquals(LoadGenerator.Live.BUCKETS - 1, LoadGenerator.Live.bucket(Long.MAX_VALUE));
        assertTrue(LoadGenerator.Live.bucket(120_000_000_000L) < LoadGenerator.Live.BUCKETS - 1, "the 2-minute cap fits");
    }
}
