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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
                1,
                3000,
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
        assertEquals(1, ticks.size());
        assertTrue(result.toJson().containsKey("steps"));
    }

    @Test
    void recordsStepFailureAndAbortsRemainingStepsInIteration() {
        JourneyConfig cfg = JourneyConfig.fromEndpoints(
                "Failing flow",
                baseUrl,
                List.of("GET /api/fail", "GET /api/accounts"),
                2,
                1);

        JourneyResult result = JourneyRunner.run(cfg);
        assertEquals(0, result.completedJourneys());
        assertTrue(result.failedJourneys() > 0);
        assertEquals(0, getCount.get(), "step 2 should not run when step 1 fails");
    }

    @Test
    void refusesATargetThatIsNotThisMachine() {
        for (String base : List.of("http://example.com", "http://127.0.0.1.example.com", "http://user@127.0.0.1:8080", "http://192.0.2.1")) {
            JourneyConfig cfg = JourneyConfig.fromEndpoints("Remote", base, List.of("GET /"), 1, 1);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JourneyRunner.run(cfg), base);
            assertTrue(e.getMessage().startsWith("refused:"), e.getMessage());
        }
    }

    @Test
    void neverFollowsARedirect() {
        server.createContext("/api/moved", ex -> {
            ex.getResponseHeaders().add("Location", baseUrl + "/api/accounts");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        JourneyResult result = JourneyRunner.run(
                JourneyConfig.fromEndpoints("Redirect", baseUrl, List.of("GET /api/moved"), 1, 1));
        assertTrue(result.failedJourneys() > 0, "a 302 is outside the step's default 2xx range");
        assertEquals(0, getCount.get(), "the redirect target must not be called");
    }

    @Test
    void extractsNestedJsonAndInterpolatesTemplates() {
        assertEquals("xyz", JourneyRunner.extractJsonField("{\"data\":{\"token\":\"xyz\"}}", "data.token"));
        assertEquals("7", JourneyRunner.extractJsonField("[{\"id\":7},{\"id\":8}]", "id"));
        assertEquals("/users/7/profile", JourneyRunner.interpolate("/users/{id}/profile", Map.of("id", "7")));
    }
}
