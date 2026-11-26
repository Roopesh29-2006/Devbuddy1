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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The app's rate limiter (429, or 503 with Retry-After) against a stub server on 127.0.0.1:
 * counted as rateLimited, never as errors, never a breaking point, and never dodged.
 */
class RateLimitTest {

    /** The stub's limit: at most this many answered requests per one-second window. */
    private static final int LIMIT_PER_SECOND = 50;

    private HttpServer server;
    private String base;
    private final Set<String> headerNames = ConcurrentHashMap.newKeySet();
    private long window;
    private int inWindow;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        // 429 above LIMIT_PER_SECOND requests per second; the others take 10 ms
        server.createContext("/limited", ex -> {
            ex.getRequestHeaders().keySet().forEach(h -> headerNames.add(h.toLowerCase(Locale.ROOT)));
            ex.getRequestBody().readAllBytes();
            if (overLimit()) {
                ex.sendResponseHeaders(429, -1);
            } else {
                sleep(10);
                ex.sendResponseHeaders(200, -1);
            }
            ex.close();
        });
        server.createContext("/busy-retry", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Retry-After", "1");
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        server.createContext("/busy", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private synchronized boolean overLimit() {
        long second = System.nanoTime() / 1_000_000_000L;
        if (second != window) {
            window = second;
            inWindow = 0;
        }
        return ++inWindow > LIMIT_PER_SECOND;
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
    void a429IsRateLimitedNotAnError() throws Exception {
        LoadGenerator.Result r = new LoadGenerator().run(spec("/limited", 5, 1_200));
        assertTrue(r.rateLimited() > 0, "the limiter kicked in: " + r);
        assertEquals(0, r.errors());
        assertEquals(Map.of(), r.errorsByKind());
        assertEquals(Map.of("429", r.rateLimited()), r.rateLimitedByKind());
        assertEquals(r.requests(), r.successes() + r.rateLimited());
        assertEquals(r.successes(), r.answered());
        // only the answered requests are timed: each took at least the stub's 10 ms
        assertEquals(r.answered(), r.latency().count());
        assertTrue(r.latency().p50Nanos() >= 10_000_000, "p50: " + r.latency().p50Nanos());
    }

    @Test
    void a503WithRetryAfterIsRateLimitedAPlain503IsAnError() throws Exception {
        LoadGenerator.Result limited = new LoadGenerator().run(spec("/busy-retry", 1, 1_000));
        assertTrue(limited.requests() > 0);
        assertEquals(limited.requests(), limited.rateLimited());
        assertEquals(Map.of("503", limited.rateLimited()), limited.rateLimitedByKind());
        assertEquals(0, limited.errors());

        LoadGenerator.Result busy = new LoadGenerator().run(spec("/busy", 1, 1_000));
        assertTrue(busy.requests() > 0);
        assertEquals(0, busy.rateLimited());
        assertEquals(busy.requests(), busy.errors());
        assertEquals(Map.of("503", busy.errors()), busy.errorsByKind());
    }

    @Test
    void aStepUpIntoTheLimiterHasNoBreakingPointAndNoErrors() throws Exception {
        List<StepUp.Level> levels = List.of(
                new StepUp.Level(1, new LoadGenerator().run(spec("/limited", 1, 1_200)), null),
                new StepUp.Level(10, new LoadGenerator().run(spec("/limited", 10, 1_200)), null));
        assertTrue(levels.get(1).load().rateLimited() > 0);
        for (StepUp.Level l : levels) {
            assertEquals(0, l.load().errors());
            assertEquals(0.0, l.errorShare());
        }
        assertNull(StepUp.breakingPoint(levels), "the limiter is protection, not the app breaking");
        assertNull(StepUp.earlyStop(levels, List.of(1, 10)));
        String text = StepUp.text("/checkout", Duration.ofMillis(1_200), levels, null, null);
        assertTrue(text.contains("No breaking point found up to 10 users."), text);
        assertTrue(text.contains("rate-limited"), text);
        assertTrue(text.contains("its protection working, not the app breaking"), text);
    }

    @Test
    void theLimiterIsNeverDodged() throws Exception {
        new LoadGenerator().run(spec("/limited", 3, 1_200));
        // what java.net.http sends on its own, plus Content-Type for the body; nothing that could
        // pose as another client (X-Forwarded-For, Forwarded, X-Real-IP, ...)
        Set<String> allowed = Set.of("host", "user-agent", "content-type", "content-length", "connection", "upgrade",
                "http2-settings");
        assertTrue(allowed.containsAll(headerNames), "headers sent: " + headerNames);
        assertTrue(headerNames.contains("content-type"));
    }

    @Test
    void classify() {
        assertEquals(429, LoadGenerator.classify(429, false));
        assertEquals(429, LoadGenerator.classify(429, true));
        assertEquals(LoadGenerator.RATE_LIMITED_503, LoadGenerator.classify(503, true));
        assertEquals(503, LoadGenerator.classify(503, false));
        assertEquals(500, LoadGenerator.classify(500, true));
    }
}
