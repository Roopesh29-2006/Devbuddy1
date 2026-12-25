package com.proofix.agent.polyglot;

import com.proofix.runner.polyglot.RepoAnalysis;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class PolyglotRepoServiceTest {

    @Test
    void recognizesGitUrlsAndSchannelErrors() {
        assertTrue(GitCloneService.isGitUrl("https://github.com/org/repo.git"));
        assertTrue(GitCloneService.isGitUrl("git@github.com:org/repo.git"));
        assertTrue(GitCloneService.isGitUrl("ssh://git@example.com/repo.git"));
        assertFalse(GitCloneService.isGitUrl("C:\\projects\\my-app"));
        assertFalse(GitCloneService.isGitUrl("/tmp/my-app"));

        assertTrue(GitCloneService.isSchannelSslFailure("fatal: unable to access '...': schannel: SEC_E_UNTRUSTED_ROOT"));
        assertTrue(GitCloneService.isSchannelSslFailure("SSL certificate problem: unable to get local issuer certificate"));
        assertFalse(GitCloneService.isSchannelSslFailure("fatal: repository not found"));

        assertEquals("fastapi", GitCloneService.slugFromUrl("https://github.com/tiangolo/fastapi.git"));
    }

    @Test
    void opensLocalRepoAndAnalyzes(@TempDir Path tempDir) throws IOException {
        Path repo = tempDir.resolve("py-app");
        Files.createDirectories(repo);
        Files.writeString(repo.resolve("requirements.txt"), "flask==3.0.0\n");
        Files.writeString(repo.resolve("app.py"), """
                from flask import Flask
                app = Flask(__name__)
                @app.route("/health")
                def health():
                    return "ok"
                """);

        List<String> progress = new ArrayList<>();
        try (PolyglotRepoService svc = new PolyglotRepoService(tempDir.resolve("ws"))) {
            PolyglotRepoService.RepoHandle handle = svc.cloneOrOpenRepo(repo.toString(), progress::add);
            assertFalse(handle.cloned());
            assertEquals(repo.toAbsolutePath().normalize(), handle.localPath());
            assertFalse(progress.isEmpty());

            RepoAnalysis analysis = svc.analyzeRepo(handle.localPath());
            assertEquals("python", analysis.primaryLanguage());
            assertEquals("flask", analysis.primaryFramework());
            assertEquals("/health", analysis.healthPath());
        }
    }

    @Test
    void attachesAndRunsQuickCheckAgainstAnyHttpApp(@TempDir Path tempDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try (PolyglotRepoService svc = new PolyglotRepoService(tempDir.resolve("ws"))) {
            PolyglotRepoService.RunningApp app = svc.attachApp(baseUrl, "/health");
            assertTrue(app.ready());
            assertFalse(app.managed());
            assertTrue(svc.activeApp().isPresent());

            List<PolyglotRepoService.QuickCheckProgress> updates = new ArrayList<>();
            PolyglotRepoService.QuickCheckResult result = svc.runQuickCheck(
                    new PolyglotRepoService.QuickCheckRequest(baseUrl, "GET", "/health", null, List.of(2, 4), 1),
                    updates::add);

            assertTrue(result.health().ok());
            assertEquals(200, result.health().statusCode());
            assertEquals(2, result.levels().size());
            assertTrue(result.totalRequests() > 0);
            assertEquals(0, result.totalErrors());
            assertFalse(updates.isEmpty());
            assertNotNull(result.summaryText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void startsAProgramOfTheAppsOwnFolder(@TempDir Path tempDir) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
        Path repo = Files.createDirectories(tempDir.resolve("repo"));
        Path script = repo.resolve(windows ? "wrapper.bat" : "wrapper");
        Files.writeString(script, windows ? "@exit /b 7\r\n" : "#!/bin/sh\nexit 7\n");
        script.toFile().setExecutable(true);
        int port;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        PolyglotRepoService service = new PolyglotRepoService(tempDir.resolve("ws"));
        PolyglotRepoService.RunningApp app = service.startApp(PolyglotRepoService.StartAppRequest.custom(repo, script.getFileName().toString(),
                "http://127.0.0.1:" + port, "/"), null);
        assertTrue(app.message().contains("exited with code 7"), app.message());
    }

    @Test
    void sanitizesPathParamsAndDefaultsWriteBody(@TempDir Path tempDir) throws Exception {
        assertEquals("/topic/1", PolyglotRepoService.sanitizePathParams("/topic/:topic_id/:slug?"));
        assertEquals("/", PolyglotRepoService.sanitizePathParams("/:lang?"));
        assertEquals("/nodeinfo/2.0", PolyglotRepoService.sanitizePathParams("/nodeinfo/2.0(.json)?"));
        assertEquals("/api/admin/plans/1", PolyglotRepoService.sanitizePathParams("/api/admin/plans/{plan_id}"));
        assertEquals("/users/1/posts/1", PolyglotRepoService.sanitizePathParams("/users/:id/posts/{post_id}"));
        assertEquals("/records/1", PolyglotRepoService.sanitizePathParams("/records/<int:record_id>"));

        List<String> receivedBodies = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/admin/plans/1", exchange -> {
            if ("PUT".equals(exchange.getRequestMethod())) {
                String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (receivedBodies) {
                    receivedBodies.add(reqBody);
                }
            }
            byte[] body = "{\"updated\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try (PolyglotRepoService svc = new PolyglotRepoService(tempDir.resolve("ws"))) {
            PolyglotRepoService.QuickCheckResult result = svc.runQuickCheck(
                    new PolyglotRepoService.QuickCheckRequest(baseUrl, "PUT", "/api/admin/plans/{plan_id}", null, List.of(2), 1),
                    null);

            assertEquals("/api/admin/plans/1", result.path());
            assertTrue(result.health().ok());
            assertTrue(result.totalRequests() > 0);
            assertEquals(0, result.totalErrors());
            assertFalse(receivedBodies.isEmpty());
            assertEquals("{}", receivedBodies.get(0));
        } finally {
            server.stop(0);
        }
    }
}
