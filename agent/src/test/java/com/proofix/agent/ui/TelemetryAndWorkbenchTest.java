package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.ChatOptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests live 1s TelemetryCollector, transparent calculations, SSE /telemetry stream, PR Proof Card endpoint, and standalone UI mode. */
class TelemetryAndWorkbenchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void telemetryCollectorComputesSystemMetricsAndTransparentCalculations() {
        try (TelemetryCollector tc = new TelemetryCollector(0)) {
            tc.setTargetP95Ms(500);
            tc.updateLiveLoad("GET /api/orders", 20, 145.5, 110.0, 85.0, 240.0, 390.0, 0.25, 1455, 4, "running");
            tc.recordLevelPoint(new TelemetryCollector.LevelPoint(5, 60.0, 40.0, 90.0, 120.0, 0.0));
            tc.recordLevelPoint(new TelemetryCollector.LevelPoint(20, 145.5, 85.0, 240.0, 390.0, 0.25));

            Map<String, Object> snap = tc.sampleNow();
            @SuppressWarnings("unchecked")
            Map<String, Object> sys = (Map<String, Object>) snap.get("system");
            @SuppressWarnings("unchecked")
            Map<String, Object> load = (Map<String, Object>) snap.get("load");
            @SuppressWarnings("unchecked")
            Map<String, Object> calc = (Map<String, Object>) snap.get("calculations");

            assertTrue(((Number) sys.get("cpuCores")).intValue() >= 1);
            assertTrue(((Number) sys.get("threads")).intValue() >= 1);
            assertTrue(((Number) sys.get("jvmUsedMb")).longValue() >= 0);
            assertEquals("GET /api/orders", load.get("endpoint"));
            assertEquals(145.5, ((Number) load.get("rps")).doubleValue());
            assertNotNull(calc.get("latencyPercentiles"));
            assertNotNull(calc.get("throughputRps"));
            assertNotNull(calc.get("errorRate"));
            assertNotNull(calc.get("resourceHeadroom"));
            assertNotNull(calc.get("uslPrediction"));
            assertNotNull(calc.get("bottleneckTriggers"));
            assertNotNull(calc.get("verdictComputation"));

            @SuppressWarnings("unchecked")
            Map<String, Object> usl = (Map<String, Object>) calc.get("uslPrediction");
            assertNotNull(usl.get("predictedPeakUsers"), "USL predicts peak users once >= 2 levels are recorded");
        }
    }

    /** p50 and p99 are the measured ones of the event, and 0 without them: never worked out from the average or the p95. */
    @Test
    void thePercentilesOfTheLiveTilesAreMeasuredNeverEstimated() {
        Events events = new Events();
        try (TelemetryCollector tc = new TelemetryCollector(0)) {
            tc.attachEvents(events);
            for (String type : java.util.List.of("progress", "level")) {
                Map<String, Object> e = new java.util.HashMap<>(Map.of("tag", "stepup", "state", "live", "page", "GET /a", "users", 5,
                        "requests", 100, "errors", 0, "avgMs", 20.0, "p95Ms", 40.0));
                e.putAll(Map.of("p50Ms", 7.0, "p99Ms", 310.0));
                events.emit(type, e);
                Map<?, ?> load = (Map<?, ?>) tc.sampleNow().get("load");
                assertEquals(7.0, load.get("p50Ms"), type);
                assertEquals(310.0, load.get("p99Ms"), type);
                e.remove("p50Ms");
                e.remove("p99Ms");
                events.emit(type, e);
                load = (Map<?, ?>) tc.sampleNow().get("load");
                assertEquals(0.0, load.get("p50Ms"), type);
                assertEquals(0.0, load.get("p99Ms"), type);
            }
        }
    }

    @Test
    void pageServesTelemetrySnapshotSseProofCardAndKnobs() throws Exception {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (Page page = Page.start(0, new PrintStream(sink, true, StandardCharsets.UTF_8), Clock.systemUTC())) {
            String base = "http://127.0.0.1:" + page.server().port();
            String token = page.server().token();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. /telemetry/snapshot
            HttpResponse<String> snapRes = http.send(HttpRequest.newBuilder(URI.create(base + "/telemetry/snapshot"))
                    .header(UiServer.TOKEN_HEADER, token).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, snapRes.statusCode());
            JsonNode snap = JSON.readTree(snapRes.body());
            assertTrue(snap.path("latest").path("system").has("systemCpuPct"));
            assertTrue(snap.path("latest").path("calculations").has("verdictComputation"));

            // 2. /knobs
            HttpResponse<String> knobsRes = http.send(HttpRequest.newBuilder(URI.create(base + "/knobs"))
                    .header(UiServer.TOKEN_HEADER, token).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, knobsRes.statusCode());
            assertTrue(JSON.readTree(knobsRes.body()).path("knobs").size() >= 4);

            // 3. /proof/card + /proof/card/svg: only from a result DevBuddy measured, never from numbers the page sends
            String payload = "{\"title\":\"Pool fix\",\"page\":\"GET /health\",\"beforeP95Ms\":920,\"afterP95Ms\":180,\"targetP95Ms\":500,\"users\":30,\"beforeRps\":40,\"afterRps\":160,\"testsPassed\":12,\"testsTotal\":12}";
            HttpResponse<String> cardRes = http.send(HttpRequest.newBuilder(URI.create(base + "/proof/card"))
                    .header(UiServer.TOKEN_HEADER, token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
            assertFalse(JSON.readTree(cardRes.body()).path("ok").asBoolean(), cardRes.body());
            assertFalse(cardRes.body().contains("PROVEN"), cardRes.body());

            page.events().emit("proof", java.util.Map.of("page", "GET /health", "what", "branch fix/pool", "result", "PROVEN",
                    "beforeP95Ms", 920.0, "afterP95Ms", 180.0, "comparedAtUsers", 30, "targetP95Ms", 500));
            cardRes = http.send(HttpRequest.newBuilder(URI.create(base + "/proof/card"))
                    .header(UiServer.TOKEN_HEADER, token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, cardRes.statusCode(), cardRes.body());
            JsonNode cardJson = JSON.readTree(cardRes.body());
            assertTrue(cardJson.path("ok").asBoolean());
            assertTrue(cardJson.path("card").path("markdown").asText().contains("PROVEN"));
            assertTrue(cardJson.path("card").path("svg").asText().contains("<svg"));

            HttpResponse<String> svgRes = http.send(HttpRequest.newBuilder(URI.create(base + "/proof/card/svg"))
                    .header(UiServer.TOKEN_HEADER, token).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, svgRes.statusCode());
            assertTrue(svgRes.body().contains("<svg"));
        }
    }

    @Test
    void standaloneUiOptionsParseWithoutGraphOrApiKey() throws Exception {
        ChatOptions opts = ChatOptions.parse(new String[] {"chat", "--ui"}, k -> null);
        assertEquals(ChatOptions.Mode.UI, opts.mode());
        assertEquals(new ChatOptions.Ui(0), opts.ui());

        ChatOptions withPort = ChatOptions.parse(new String[] {"chat", "--ui", "--ui-port", "18091"}, k -> null);
        assertEquals(ChatOptions.Mode.UI, withPort.mode());
        assertEquals(new ChatOptions.Ui(18091), withPort.ui());
    }

    @Test
    void cloneAndAnalyzeEmitsPolyglotFlowEvent() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("devbuddy-flow-test");
        try {
            java.nio.file.Files.writeString(tmp.resolve("requirements.txt"), "fastapi\nuvicorn\n");
            java.nio.file.Files.writeString(tmp.resolve("main.py"),
                    "from fastapi import FastAPI\napp = FastAPI()\n@app.get('/health')\ndef health():\n    return {'ok': True}\n");

            Events events = new Events();
            java.util.List<Map<String, Object>> flowEvents = new java.util.ArrayList<>();
            events.watch((type, ev) -> {
                if ("flow".equals(type)) flowEvents.add(ev);
            });
            try (TelemetryCollector tc = new TelemetryCollector(0);
                 UiWorkbench wb = new UiWorkbench(events, tc)) {
                Map<String, Object> res = wb.cloneAndAnalyze(tmp.toString());
                assertTrue(Boolean.TRUE.equals(res.get("ok")));
            }
            assertEquals(1, flowEvents.size());
            Map<String, Object> flow = flowEvents.get(0);
            assertNotNull(flow.get("nodes"));
            assertNotNull(flow.get("edges"));
            assertTrue(((java.util.List<?>) flow.get("nodes")).size() >= 3);
        } finally {
            try (var walk = java.nio.file.Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void chatAskRoutesToClonedRepoSelectedEndpointAndSubstitutesPathParams() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("devbuddy-chat-polyglot-test");
        com.sun.net.httpserver.HttpServer target = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 16);
        java.util.concurrent.atomic.AtomicReference<String> seenPath = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> seenBody = new java.util.concurrent.atomic.AtomicReference<>();
        target.createContext("/api/admin/plans/", x -> {
            seenPath.set(x.getRequestURI().getPath());
            seenBody.set(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, resp.length);
            try (var o = x.getResponseBody()) {
                o.write(resp);
            }
        });
        target.start();
        try {
            java.nio.file.Files.writeString(tmp.resolve("requirements.txt"), "fastapi\nuvicorn\n");
            java.nio.file.Files.writeString(tmp.resolve("main.py"),
                    "from fastapi import FastAPI\napp = FastAPI()\n@app.put('/api/admin/plans/{plan_id}')\ndef update_plan(plan_id: int):\n    return {'ok': True}\n");

            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (Page page = Page.start(0, new PrintStream(sink, true, StandardCharsets.UTF_8), Clock.systemUTC())) {
                String uiBase = "http://127.0.0.1:" + page.server().port();
                String token = page.server().token();
                String targetBase = "http://127.0.0.1:" + target.getAddress().getPort();
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

                // 1. Clone/open the local FastAPI repo
                String cloneBody = JSON.writeValueAsString(Map.of("source", tmp.toString()));
                HttpResponse<String> cloneRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/repo/clone"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(cloneBody)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, cloneRes.statusCode(), cloneRes.body());
                assertTrue(page.workbench().hasClonedRepo());

                page.workbench().startOrAttach(true, "", targetBase, "/");
                // 2. Ask in chat to test selected templated endpoint
                String askBody = JSON.writeValueAsString(Map.of(
                        "text", "test with 4 users",
                        "baseUrl", targetBase,
                        "method", "PUT",
                        "path", "/api/admin/plans/{plan_id}",
                        "secondsPerLevel", 2,
                        "targetP95Ms", 1000,
                        "allowWrite", java.util.List.of("PUT /api/admin/plans/{plan_id}"),
                        "testDatabase", true));
                HttpResponse<String> askRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/ask"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(askBody)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, askRes.statusCode(), askRes.body());

                // 3. Wait up to 15s for the agent summary event
                long deadline = System.currentTimeMillis() + 15_000;
                java.util.List<Map<String, Object>> agentEvents = java.util.List.of();
                while (System.currentTimeMillis() < deadline) {
                    agentEvents = page.events().of("agent");
                    if (!agentEvents.isEmpty()) break;
                    Thread.sleep(100);
                }
                assertTrue(!agentEvents.isEmpty(), "Expected agent reply in chat pane");
                assertEquals("/api/admin/plans/1", seenPath.get(), "Path param {plan_id} should be substituted with 1");
                assertEquals("{}", seenBody.get(), "PUT without body should default to {}");
                String reply = String.valueOf(agentEvents.get(0).get("text"));
                assertTrue(reply.contains("PUT /api/admin/plans/"), "Agent reply should cite tested endpoint: " + reply);
                assertTrue(!page.events().of("verdict").isEmpty(), "Verdict event emitted");
            }
        } finally {
            target.stop(0);
            try (var walk = java.nio.file.Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    void checkAllEndpointsSweepsPublicAndAuthRoutesWithoutAborting() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("devbuddy-sweep-test");
        com.sun.net.httpserver.HttpServer target = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 16);
        target.createContext("/ok", x -> {
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/slow", x -> {
            try { Thread.sleep(25); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            byte[] resp = "{\"slow\":true}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/admin", x -> {
            byte[] resp = "{\"detail\":\"Unauthorized\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(401, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        java.util.concurrent.atomic.AtomicInteger createRequests = new java.util.concurrent.atomic.AtomicInteger();
        target.createContext("/create", x -> {
            createRequests.incrementAndGet();
            byte[] resp = "{\"detail\":\"Missing field\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(422, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.start();
        try {
            java.nio.file.Files.writeString(tmp.resolve("requirements.txt"), "fastapi\nuvicorn\n");
            java.nio.file.Files.writeString(tmp.resolve("main.py"),
                    "from fastapi import FastAPI\napp = FastAPI()\n"
                            + "@app.get('/ok')\ndef ok(): return {'ok': True}\n"
                            + "@app.get('/slow')\ndef slow(): return {'slow': True}\n"
                            + "@app.get('/admin')\ndef admin(): return {'admin': False}\n"
                            + "@app.post('/create')\ndef create(): return {'created': True}\n");

            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (Page page = Page.start(0, new PrintStream(sink, true, StandardCharsets.UTF_8), Clock.systemUTC())) {
                String uiBase = "http://127.0.0.1:" + page.server().port();
                String token = page.server().token();
                String targetBase = "http://127.0.0.1:" + target.getAddress().getPort();
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

                HttpResponse<String> cloneRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/repo/clone"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("source", tmp.toString()))))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, cloneRes.statusCode(), cloneRes.body());

                page.workbench().startOrAttach(true, "", targetBase, "/");
                String sweepBody = JSON.writeValueAsString(Map.of(
                        "baseUrl", targetBase,
                        "levels", java.util.List.of(4),
                        "targetP95Ms", 1000));
                HttpResponse<String> sweepRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/repo/check-all"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(sweepBody)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, sweepRes.statusCode(), sweepRes.body());

                long deadline = System.currentTimeMillis() + 20_000;
                java.util.List<Map<String, Object>> doneEvents = java.util.List.of();
                while (System.currentTimeMillis() < deadline) {
                    doneEvents = page.events().of("sweep_done");
                    if (!doneEvents.isEmpty()) break;
                    Thread.sleep(100);
                }
                assertTrue(!doneEvents.isEmpty(), "Expected sweep_done event");
                Map<String, Object> done = doneEvents.get(0);
                assertEquals(4, ((Number) done.get("total")).intValue());
                assertEquals(1, ((Number) done.get("authRequired")).intValue());
                assertEquals(0, ((Number) done.get("schemaRequired")).intValue());
                assertEquals(1, ((Number) done.get("skipped")).intValue(), "POST /create changes data: listed, not sent");
                assertEquals(0, createRequests.get());
                assertEquals(0, ((Number) done.get("errors")).intValue());
                int passed = ((Number) done.get("passed")).intValue();
                int degraded = ((Number) done.get("degraded")).intValue();
                assertEquals(2, passed + degraded);

                java.util.List<Map<String, Object>> flowEvents = page.events().of("flow");
                assertTrue(flowEvents.stream().anyMatch(f ->
                        f.get("nodes") instanceof java.util.List<?> n && n.size() >= 5),
                        "Expected multi-branch fan-out flow event with >= 5 nodes");

                HttpResponse<String> adviceRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/ask"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                                Map.of("text", "how can i improve degraded ones"))))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, adviceRes.statusCode(), adviceRes.body());
                java.util.List<Map<String, Object>> agentEvents = page.events().of("agent");
                assertTrue(agentEvents.stream().anyMatch(a ->
                        String.valueOf(a.get("text")).contains("uvicorn")),
                        "Expected polyglot advice referencing python/uvicorn instead of Java fallback");
            }
        } finally {
            target.stop(0);
            try (var walk = java.nio.file.Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void initialAnalysisAndSweepEmitAllTenEndpointsWithoutTruncation() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("devbuddy-all-eps-test");
        com.sun.net.httpserver.HttpServer target = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 32);
        target.createContext("/ep1", x -> {
            byte[] resp = "{\"id\":1}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep2", x -> {
            byte[] resp = "{\"id\":2}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep3", x -> {
            byte[] resp = "{\"detail\":\"auth\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(401, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep4", x -> {
            byte[] resp = "{\"detail\":\"auth\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(403, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep5", x -> {
            byte[] resp = "{\"detail\":\"schema\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(422, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep6", x -> {
            byte[] resp = "{\"detail\":\"schema\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(400, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep7", x -> {
            byte[] resp = "{\"detail\":\"missing\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(404, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep8", x -> {
            byte[] resp = "{\"detail\":\"missing\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(404, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep9", x -> {
            byte[] resp = "{\"detail\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(500, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.createContext("/ep10", x -> {
            byte[] resp = "{\"detail\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(503, resp.length);
            try (var o = x.getResponseBody()) { o.write(resp); }
        });
        target.start();
        try {
            java.nio.file.Files.writeString(tmp.resolve("requirements.txt"), "fastapi\nuvicorn\n");
            java.nio.file.Files.writeString(tmp.resolve("main.py"),
                    "from fastapi import FastAPI\napp = FastAPI()\n"
                            + "@app.get('/ep1')\ndef ep1(): return {'id': 1}\n"
                            + "@app.get('/ep2')\ndef ep2(): return {'id': 2}\n"
                            + "@app.get('/ep3')\ndef ep3(): return {'id': 3}\n"
                            + "@app.get('/ep4')\ndef ep4(): return {'id': 4}\n"
                            + "@app.post('/ep5')\ndef ep5(): return {'id': 5}\n"
                            + "@app.post('/ep6')\ndef ep6(): return {'id': 6}\n"
                            + "@app.get('/ep7')\ndef ep7(): return {'id': 7}\n"
                            + "@app.get('/ep8')\ndef ep8(): return {'id': 8}\n"
                            + "@app.get('/ep9')\ndef ep9(): return {'id': 9}\n"
                            + "@app.get('/ep10')\ndef ep10(): return {'id': 10}\n");

            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (Page page = Page.start(0, new PrintStream(sink, true, StandardCharsets.UTF_8), Clock.systemUTC())) {
                String uiBase = "http://127.0.0.1:" + page.server().port();
                String token = page.server().token();
                String targetBase = "http://127.0.0.1:" + target.getAddress().getPort();
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

                // 1. Initial clone/analyze must emit ALL 10 endpoints (no 4-endpoint cap)
                HttpResponse<String> cloneRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/repo/clone"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("source", tmp.toString()))))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, cloneRes.statusCode(), cloneRes.body());

                java.util.List<Map<String, Object>> initialFlows = page.events().of("flow");
                assertEquals(1, initialFlows.size(), "Expected initial analysis flow event");
                java.util.List<Map<String, Object>> initNodes = (java.util.List<Map<String, Object>>) initialFlows.get(0).get("nodes");
                java.util.List<Map<String, Object>> initEpNodes = initNodes.stream()
                        .filter(n -> "endpoint".equals(n.get("kind")))
                        .toList();
                assertEquals(10, initEpNodes.size(), "Expected all 10 discovered endpoints in initial flow");
                for (Map<String, Object> n : initEpNodes) {
                    assertNotNull(n.get("method"));
                    assertNotNull(n.get("path"));
                    assertEquals(Boolean.FALSE, n.get("loadTested"));
                }

                page.workbench().startOrAttach(true, "", targetBase, "/");
                // 2. Sweep must emit ALL 10 endpoints (no 6-endpoint cap) with enriched telemetry metadata
                String sweepBody = JSON.writeValueAsString(Map.of(
                        "baseUrl", targetBase,
                        "levels", java.util.List.of(2),
                        "targetP95Ms", 1000));
                HttpResponse<String> sweepRes = http.send(HttpRequest.newBuilder(URI.create(uiBase + "/repo/check-all"))
                        .header(UiServer.TOKEN_HEADER, token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(sweepBody)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, sweepRes.statusCode(), sweepRes.body());

                long deadline = System.currentTimeMillis() + 25_000;
                while (System.currentTimeMillis() < deadline) {
                    if (!page.events().of("sweep_done").isEmpty()) break;
                    Thread.sleep(100);
                }
                assertTrue(!page.events().of("sweep_done").isEmpty(), "Expected sweep_done event");

                java.util.List<Map<String, Object>> allFlows = page.events().of("flow");
                Map<String, Object> lastFlow = allFlows.get(allFlows.size() - 1);
                java.util.List<Map<String, Object>> sweepNodes = (java.util.List<Map<String, Object>>) lastFlow.get("nodes");
                java.util.List<Map<String, Object>> sweepEpNodes = sweepNodes.stream()
                        .filter(n -> "endpoint".equals(n.get("kind")))
                        .toList();
                assertEquals(10, sweepEpNodes.size(), "Expected all 10 probed/live endpoints in sweep flow");

                java.util.Set<String> seenPaths = new java.util.HashSet<>();
                long loadTestedCount = 0;
                for (Map<String, Object> n : sweepEpNodes) {
                    assertNotNull(n.get("id"));
                    assertNotNull(n.get("name"));
                    assertNotNull(n.get("full"));
                    assertNotNull(n.get("col"));
                    assertNotNull(n.get("share"));
                    assertNotNull(n.get("band"));
                    assertNotNull(n.get("method"));
                    assertNotNull(n.get("path"));
                    assertNotNull(n.get("status"));
                    assertNotNull(n.get("httpCode"));
                    assertNotNull(n.get("probeMs"));
                    assertNotNull(n.get("p95Ms"));
                    assertNotNull(n.get("rps"));
                    assertNotNull(n.get("errorRatePct"));
                    assertNotNull(n.get("loadTested"));
                    seenPaths.add(String.valueOf(n.get("path")));
                    if (Boolean.TRUE.equals(n.get("loadTested"))) loadTestedCount++;
                }
                assertEquals(10, seenPaths.size(), "All 10 distinct endpoint paths must be present");
                assertEquals(2, loadTestedCount, "Expected the 2 healthy GET endpoints to be marked loadTested=true");
            }
        } finally {
            target.stop(0);
            try (var walk = java.nio.file.Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
