package com.proofix.agent.setup;

import com.proofix.agent.app.AppHost;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.RateLoadGenerator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** devbuddy test in attach mode against a local stub: health checked, header login used, report written, no secret anywhere. */
class TestCommandTest {

    static final String TOKEN = "tok-9f8e7d6c5b4a";
    HttpServer server;
    final AtomicInteger unauthorized = new AtomicInteger();
    @TempDir
    Path dir;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 500);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            boolean health = x.getRequestURI().getPath().equals("/health");
            boolean ok = health || ("Bearer " + TOKEN).equals(x.getRequestHeaders().getFirst("Authorization"));
            if (!ok) unauthorized.incrementAndGet();
            x.sendResponseHeaders(ok ? 200 : 401, -1);
            x.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    TestCommand.Env env(Map<String, String> vars) {
        AppHost host = new AppHost(AppHost.REAL.launcher(), () -> vars, t -> {}, t -> {});
        return new TestCommand.Env(dir, new AngioPaths(dir.resolve("data")), host, Clock.systemUTC(), RetryingLlm.Sleeper.REAL, null,
                Duration.ZERO, auth -> new RateLoadGenerator(auth, Duration.ofSeconds(5), Duration.ofSeconds(2)), TestCommand.SignalReader.NONE);
    }

    void config(String extra) throws Exception {
        Files.writeString(dir.resolve("devbuddy.yml"), "target: {mode: attach, port: " + server.getAddress().getPort() + "}\n"
                + "ready: {healthUrl: /health}\n"
                + "load: {targetUsers: 200, secondsBetweenClicks: 10, startRate: 10, secondsPerLevel: 5}\n"
                + "auth: {type: header, headerName: Authorization, headerValueEnv: DEVBUDDY_AUTH_TOKEN, headerPrefix: 'Bearer '}\n"
                + "pages: {include: ['GET /accounts', 'GET /accounts/{id}'], samples: {id: '7'}}\n" + extra);
    }

    @Test
    void attachRunWritesASelfContainedReportWithoutTheToken() throws Exception {
        config("");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = TestCommand.run(new String[]{"test", "--config", "devbuddy.yml", "--report-dir", "rep"}, env(Map.of("DEVBUDDY_AUTH_TOKEN", TOKEN)),
                new PrintStream(out, true), new PrintStream(err, true));
        assertEquals(0, code, err.toString());
        assertEquals(0, unauthorized.get());
        String html = Files.readString(dir.resolve("rep/report.html"));
        String json = Files.readString(dir.resolve("rep/report.json"));
        assertTrue(html.contains("Yes (MEASURED)") || html.contains("MEASURED"), html);
        assertTrue(html.contains("GET /accounts/{id}"));
        assertFalse(html.contains("<script") || html.contains("http://") || html.contains("https://") || html.contains("@import"));
        for (String s : new String[]{html, json, out.toString(), err.toString()}) {
            assertFalse(s.contains(TOKEN));
            assertFalse(s.contains(dir.toString()));
        }
        assertTrue(out.toString().contains("Report: rep/report.html"), out.toString());
    }

    @Test
    void aMissingTokenOrDeadAppIsRefusedBeforeAnyLoad() throws Exception {
        config("");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = TestCommand.run(new String[]{"test"}, env(Map.of()), new PrintStream(new ByteArrayOutputStream()), new PrintStream(err, true));
        assertEquals(TestCommand.USAGE_ERROR, code);
        assertTrue(err.toString().contains("DEVBUDDY_AUTH_TOKEN"), err.toString());
        server.stop(0);
        err.reset();
        code = TestCommand.run(new String[]{"test"}, env(Map.of("DEVBUDDY_AUTH_TOKEN", TOKEN)), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true));
        assertEquals(TestCommand.APP_ERROR, code);
        assertFalse(Files.exists(dir.resolve("devbuddy-reports")));
    }

    @Test
    void remoteWithoutTheFlagIsRefused() throws Exception {
        Files.writeString(dir.resolve("devbuddy.yml"), "target: {mode: remote, url: 'https://staging.example.test'}\nready: {healthUrl: /health}\n"
                + "pages: {include: ['GET /']}\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(TestCommand.USAGE_ERROR, TestCommand.run(new String[]{"test"}, env(Map.of()), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true)));
        assertTrue(err.toString().contains("--i-own-this-host") || err.toString().contains("verify-host"), err.toString());
    }
}
