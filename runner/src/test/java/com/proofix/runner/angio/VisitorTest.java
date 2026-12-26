package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Load with a login: every request carries it, and the first answer that asks for it again ends the run without a result. */
class VisitorTest {

    HttpServer app;
    String base;
    final AtomicInteger asked = new AtomicInteger();
    final Map<String, Integer> headers = new ConcurrentHashMap<>();
    volatile int losesAfter = Integer.MAX_VALUE;
    volatile Duration takes = Duration.ZERO;

    @BeforeEach
    void start() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 256);
        app.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        app.createContext("/", x -> {
            int n = asked.incrementAndGet();
            headers.merge(new TreeMap<>(x.getRequestHeaders()).toString(), 1, Integer::sum);
            try {
                Thread.sleep(takes);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] b = (n > losesAfter ? "please log in" : "your page").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length); // a login page that answers 200
            x.getResponseBody().write(b);
            x.close();
        });
        app.start();
        base = "http://127.0.0.1:" + app.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        app.stop(0);
    }

    private static final Visitor ANN = new Visitor() {
        @Override
        public void apply(HttpRequest.Builder b, URI to) {
            b.setHeader("Cookie", "sid=ann");
        }

        @Override
        public boolean asked(int status, HttpHeaders h, byte[] body) {
            return new String(body, StandardCharsets.UTF_8).contains("log in");
        }
    };

    private LoadGenerator.Spec spec(Visitor v, int seconds) {
        return new LoadGenerator.Spec(base, "GET", "/mine", null, 4, Duration.ofSeconds(seconds), Duration.ZERO, v);
    }

    private RateLoadGenerator.LevelResult rate(Visitor v, int seconds) throws AngioException {
        return RateLoadGenerator.as(v).run(List.of(RateLoadGenerator.Page.of(VerifiedTarget.loopback(base), "GET /mine", "GET", "/mine", null, null)),
                new RateLoadGenerator.LevelSpec(50, Duration.ofSeconds(seconds)), new RateLoadGenerator.Caps(100, Duration.ofSeconds(30), 0.5, 3), null);
    }

    @Test
    void everyRequestCarriesTheLogin() throws Exception {
        LoadGenerator.Result r = new LoadGenerator().run(spec(ANN, 1));
        assertEquals(r.requests(), r.successes());
        assertEquals(50, rate(ANN, 1).ok());
        assertTrue(headers.keySet().stream().allMatch(h -> h.contains("sid=ann")), headers.toString());
    }

    @Test
    void aLoginThatIsLostEndsTheRunAtOnce() {
        losesAfter = 20;
        long t0 = System.nanoTime();
        AngioException e = assertThrows(LoginLostException.class, () -> new LoadGenerator().run(spec(ANN, 20)));
        assertEquals("The login was lost", e.getMessage());
        asked.set(0);
        assertThrows(LoginLostException.class, () -> rate(ANN, 20));
        assertTrue(System.nanoTime() - t0 < 10_000_000_000L, "it doesn't go on to the end");
    }

    /** Users who still wait for a slow page don't hold the run. */
    @Test
    void slowAnswersDontHoldIt() {
        losesAfter = 0;
        takes = Duration.ofMillis(300);
        assertThrows(LoginLostException.class, () -> new LoadGenerator().run(spec(ANN, 20)));
    }

    /** The same request, header by header, whether or not this DevBuddy knows logins. */
    @Test
    void withoutALoginNothingIsAddedOrJudged() throws Exception {
        losesAfter = 0; // each answer says "log in"
        LoadGenerator.Result r = new LoadGenerator().run(new LoadGenerator.Spec(base, "GET", "/mine", null, 4, Duration.ofSeconds(1), Duration.ZERO));
        assertEquals(r.requests(), r.successes());
        assertEquals(50, rate(null, 1).ok());
        assertEquals(1, headers.size(), headers.toString());
        assertEquals(java.util.Set.of("Connection", "Http2-settings", "Host", "Upgrade", "User-agent").stream().filter(headers.toString()::contains).collect(java.util.stream.Collectors.toSet()),
                java.util.Set.of("Host", "User-agent"), headers.toString());
        assertTrue(headers.keySet().stream().noneMatch(h -> h.contains("Cookie")));
    }
}
