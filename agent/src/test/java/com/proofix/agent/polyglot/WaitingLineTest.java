package com.proofix.agent.polyglot;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Only a line that a very simple page waits in too clears a page; in any doubt the warning stays. */
class WaitingLineTest {

    HttpServer app;
    ExecutorService workers;
    volatile boolean slash;

    private String serve(int threads) throws Exception {
        workers = Executors.newFixedThreadPool(threads);
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        app.setExecutor(workers);
        app.createContext("/", x -> {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String path = x.getRequestURI().getPath();
            boolean moved = slash && !path.endsWith("/");
            if (moved) x.getResponseHeaders().add("Location", path + "/");
            x.sendResponseHeaders(moved ? 301 : 404, -1);
            x.close();
        });
        app.start();
        return "http://127.0.0.1:" + app.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        if (app != null) app.stop(0);
        if (workers != null) workers.shutdownNow();
    }

    private static PolyglotRepoService.LevelSummary level(int users, double ms) {
        return new PolyglotRepoService.LevelSummary(users, 100, 100, 0, 0, 0, 1000 * users / ms, ms, ms, ms, ms, ms);
    }

    private static PolyglotRepoService.QuickCheckResult slow(String base, double one, double five, long errors) {
        return new PolyglotRepoService.QuickCheckResult(base, "GET", "/list", null, List.of(level(1, one), level(5, five)), 5, "slower", null, "DEGRADED",
                "Step-up\nBreaking point: about 5 users (slowest 5% went from 30 ms to 150 ms). Each list made 4 database calls.", 200, errors, 30, one, five);
    }

    @Test
    void aLineAtTheServerIsNotThePagesFault() throws Exception {
        PolyglotRepoService.QuickCheckResult r = WaitingLine.judge(slow(serve(1), 30, 150, 0), 1000, true, false);
        assertEquals("HEALTHY", r.verdict());
        assertNull(r.breakingPointUsers());
        assertTrue(r.summaryText().contains("not because of this page") && !r.summaryText().contains("Breaking point")
                && r.summaryText().endsWith("Each list made 4 database calls."), r.summaryText());
    }

    @Test
    void anAppThatFirstAddsASlashIsAskedThere() throws Exception {
        slash = true;
        assertEquals("HEALTHY", WaitingLine.judge(slow(serve(1), 30, 150, 0), 1000, true, false).verdict());
    }

    @Test
    void aServerWithFreeWorkersLeavesTheBlameWithThePage() throws Exception {
        PolyglotRepoService.QuickCheckResult bad = slow(serve(8), 30, 150, 0);
        assertSame(bad, WaitingLine.judge(bad, 1000, true, false));
    }

    @Test
    void anythingElseAgainstThePageKeepsTheWarning() throws Exception {
        String base = serve(1);
        PolyglotRepoService.QuickCheckResult bad = slow(base, 30, 150, 0);
        assertSame(bad, WaitingLine.judge(bad, 100, true, false), "over the target");
        assertSame(bad, WaitingLine.judge(bad, 1000, true, true), "a problem was found");
        assertSame(bad, WaitingLine.judge(bad, 1000, false, false), "DevBuddy couldn't look inside");
        PolyglotRepoService.QuickCheckResult errors = slow(base, 30, 150, 1);
        assertSame(errors, WaitingLine.judge(errors, 1000, true, false), "errors");
        PolyglotRepoService.QuickCheckResult longer = slow(base, 30, 400, 0);
        assertSame(longer, WaitingLine.judge(longer, 1000, true, false), "longer than the line");
        PolyglotRepoService.QuickCheckResult fast = slow(base, 2, 9, 0);
        assertSame(fast, WaitingLine.judge(fast, 1000, true, false), "the unknown address is slower than the page");
    }
}
