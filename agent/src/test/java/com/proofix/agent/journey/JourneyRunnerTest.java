package com.proofix.agent.journey;

import com.proofix.agent.settings.ExperimentKnobs;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link JourneyRunner}: multi-step GET -> POST flows, JSON extraction, cookies, and fault hook. */
class JourneyRunnerTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger getCount = new AtomicInteger();
    private final AtomicInteger postCount = new AtomicInteger();
    private final AtomicReference<String> lastPostedPath = new AtomicReference<>();
    private final AtomicReference<String> lastCookie = new AtomicReference<>();
    private final AtomicReference<String> lastDelayHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/accounts", ex -> {
            getCount.incrementAndGet();
            byte[] body = "{\"id\":\"acc-42\",\"status\":\"active\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.getResponseHeaders().add("Set-Cookie", "sid=tok999; Path=/");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/api/accounts/acc-42/transfer", ex -> {
            postCount.incrementAndGet();
            lastPostedPath.set(ex.getRequestURI().getPath());
            lastCookie.set(ex.getRequestHeaders().getFirst("Cookie"));
            lastDelayHeader.set(ex.getRequestHeaders().getFirst(ExperimentKnobs.HEADER_OUTBOUND_DELAY_MS));
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(201, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/api/fail", ex -> {
            byte[] body = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void executesGetThenPostWithExtractedIdAndCookiesAndProgress() {
        JourneyStep step1 = new JourneyStep("Fetch account", "GET", "/api/accounts", Map.of(), null, "id", "accountId", 0, 200, 299);
        JourneyStep step2 = new JourneyStep("Submit transfer", "POST", "/api/accounts/{accountId}/transfer",
                Map.of(), "{\"amount\":10,\"account\":\"{accountId}\"}", null, null, 0, 200, 299);

        JourneyConfig cfg = new JourneyConfig(
                "Account transfer flow",
                baseUrl,
                List.of(step1, step2),
                3,
                5, // on a busy computer the first request alone can take several seconds
                20_000,
                new ExperimentKnobs.OutboundFaultConfig(true, 10, 0, 0.0, "*"));

        List<JourneyProgress> ticks = Collections.synchronizedList(new ArrayList<>());
        JourneyResult result = JourneyRunner.run(cfg, ticks::add);

        assertTrue(result.completedJourneys() > 0, "expected completed journeys");
        assertEquals(0, result.failedJourneys());
        assertEquals(2, result.steps().size());
        assertTrue(getCount.get() > 0);
        assertTrue(postCount.get() > 0);
        assertEquals("/api/accounts/acc-42/transfer", lastPostedPath.get());
        assertEquals("sid=tok999", lastCookie.get());
        assertEquals("10", lastDelayHeader.get());
        assertEquals(5, ticks.size());
        assertTrue(result.toJson().containsKey("steps"));
    }

    @Test
    void recordsStepFailureAndAbortsRemainingStepsInIteration() {
        JourneyConfig cfg = JourneyConfig.fromEndpoints(
                "Failing flow",
                baseUrl,
                List.of("GET /api/fail", "GET /api/accounts"),
                2,
                3);

        JourneyResult result = JourneyRunner.run(cfg);
        assertEquals(0, result.completedJourneys());
        assertTrue(result.failedJourneys() > 0);
        assertEquals(0, getCount.get(), "step 2 should not run when step 1 fails");
    }

    @Test
    void extractsNestedJsonAndInterpolatesTemplates() {
        assertEquals("xyz", JourneyRunner.extractJsonField("{\"data\":{\"token\":\"xyz\"}}", "data.token"));
        assertEquals("7", JourneyRunner.extractJsonField("[{\"id\":7},{\"id\":8}]", "id"));
        assertEquals("/users/7/profile", JourneyRunner.interpolate("/users/{id}/profile", Map.of("id", "7")));
    }
}
