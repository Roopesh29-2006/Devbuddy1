package com.proofix.agent.rate;

import com.proofix.agent.budget.Budget;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.evidence.NumberCheck;
import com.proofix.agent.setup.DevBuddyConfig;
import com.proofix.agent.setup.PagePlan;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** run_rate_test: asked first, then measured; the target answer is MEASURED when the target rate ran. */
class RateToolTest {

    HttpServer server;
    DevBuddyConfig config;
    final List<String> asked = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 500);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        server.start();
        config = DevBuddyConfig.parse("target: {mode: attach, port: " + server.getAddress().getPort() + "}\n"
                + "ready: {healthUrl: /health}\nload: {targetUsers: 500, secondsBetweenClicks: 10, startRate: 25, secondsPerLevel: 5}\n");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    RateTool tool(boolean yes, ByteArrayOutputStream out) {
        return new RateTool(config, () -> new RateTest.Inputs(config, VerifiedTarget.loopback(config.target().baseUrl()), RequestAuth.none(),
                new PagePlan.Plan(List.of(new PagePlan.Planned("GET /accounts", "GET", "/accounts", null, false)), List.of(), List.of()),
                Duration.ZERO), new Budget(Clock.systemUTC()), a -> {
            asked.add(a.question());
            return yes;
        }, new RateLoadGenerator(RequestAuth.none(), Duration.ofSeconds(5), Duration.ofSeconds(2)), new PrintStream(out), null, Duration.ZERO);
    }

    @Test
    void aNoRunsNothing() throws Exception {
        Map<String, Object> r = tool(false, new ByteArrayOutputStream()).call(Map.of());
        assertEquals(false, r.get("ran"));
        assertTrue(asked.get(0).contains("25, 50 requests per second"), asked.get(0));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theTargetRateMeasuredIsLabelledMeasured() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<String, Object> r = tool(true, out).call(Map.of());
        // On a busy computer the tool rightly blames the computer and skips the headroom: measure again, at most twice.
        for (int again = 0; again < 2 && String.valueOf(r.get("measured")).contains("limitedByTestMachine=true"); again++) {
            r = tool(true, out).call(Map.of());
        }
        assertEquals(true, r.get("ran"));
        Map<String, Object> measured = (Map<String, Object>) r.get("measured");
        assertEquals("MEASURED", measured.get("label"));
        assertEquals(4, ((List<?>) measured.get("levels")).size(), "25 and 50 per second, then 75 and 100 for the headroom: " + measured);
        assertEquals("MEASURED", ((Map<String, Object>) measured.get("headroom")).get("label"));
        assertTrue(asked.get(0).contains("25, 50 requests per second, then 75, 100 if the target is met (headroom), 5 s each"), asked.get(0));
        Map<String, Object> at = (Map<String, Object>) r.get("atTarget");
        assertEquals("MEASURED", at.get("label"));
        Map<String, Object> verdict = (Map<String, Object>) r.get("verdict");
        assertEquals("YES", verdict.get("answer"));
        assertTrue(out.toString().contains("500 people, each clicking every 10 seconds, send about 50 requests per second"), out.toString());
        Ledger l = new Ledger();
        l.addToolResult(r);
        assertTrue(l.values().stream().noneMatch(Ledger.Value::predicted));
        assertEquals(List.of(), NumberCheck.unbacked("The target of 50 requests per second was measured.", l));
    }
}
