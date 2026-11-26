package com.proofix.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.TestMap;
import com.proofix.agent.budget.Budget;
import com.proofix.runner.angio.AngioPaths;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * run_stepup through the runner's real step-up against a stub app on 127.0.0.1 that answers 429
 * above 50 requests per second: rateLimited per level, errors 0, no breaking point.
 * (About 30 s: the minimum level length and the wait for traces that never come.)
 */
class StepUpRateLimitEndToEndTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private String base;
    private long window;
    private int inWindow;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/checkout", ex -> {
            ex.getRequestBody().readAllBytes();
            if (overLimit()) {
                ex.sendResponseHeaders(429, -1);
            } else {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ex.sendResponseHeaders(200, -1);
            }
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
        return ++inWindow > 50;
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void theLimiterIsCountedAsRateLimitedNotAsTheAppBreaking() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        ByteArrayOutputStream progress = new ByteArrayOutputStream();
        StepUpTool tool = new StepUpTool(graph, base, "{\"cartId\":1}".getBytes(), new Budget(Clock.systemUTC()), p -> true,
                StepUpExecutor.real(paths), new PrintStream(progress, true, StandardCharsets.UTF_8));

        Map<String, Object> r = tool.invoke(Map.of("page", "POST /checkout", "levels", List.of(1, 5), "secondsPerLevel", 5));

        assertEquals(true, r.get("ran"), r.toString());
        List<?> levels = (List<?>) r.get("levels");
        assertEquals(2, levels.size(), r.toString());
        for (Object o : levels) {
            Map<?, ?> l = (Map<?, ?>) o;
            assertEquals(0L, l.get("errors"), r.toString());
            assertTrue(((Number) l.get("rateLimited")).longValue() > 0, r.toString());
        }
        assertNull(r.get("breakingPoint"), r.toString());
        assertEquals(1, ((Map<?, ?>) r.get("rateLimiterSeen")).get("atUsers"));
        String p = progress.toString(StandardCharsets.UTF_8);
        assertTrue(p.contains("Testing 5 users... done: avg "), p);
        assertTrue(p.contains("rate-limited"), p);
        String json = new ObjectMapper().writeValueAsString(r);
        assertEquals(List.of(), ToolResultsAreSafeTest.leaks(json, tmp), json);
    }
}
