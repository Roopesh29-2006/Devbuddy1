package com.proofix.agent.setup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.proofix.agent.ChatMain;
import com.proofix.agent.ChatOptions;
import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedExecutor;
import com.proofix.agent.ScriptedLlm;
import com.proofix.agent.TestMap;
import com.proofix.runner.angio.AngioPaths;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** chat --config: the config fills the chat's options and adds run_rate_test; remote mode stays out of the chat. */
class ConfigChatTest {

    @TempDir
    Path dir;

    @Test
    void localModeStartsTheBuiltJarAndRemoteIsRefused() throws Exception {
        Path app = Files.createDirectories(dir.resolve("my app/target"));
        Files.writeString(app.resolve("shop-1.0.jar"), "x");
        Files.writeString(dir.resolve("devbuddy.yml"), "target: {mode: local, appDir: 'my app', port: 8085}\n"
                + "start: {jar: 'target/*.jar', jfr: false}\nready: {healthUrl: /actuator/health, timeoutSeconds: 90}\nload: {targetP95Ms: 700}\n");
        ConfigChat.Expanded x = ConfigChat.expand(new String[]{"chat", "--config", "devbuddy.yml", "--graph", "g.rl"}, dir,
                new AngioPaths(dir.resolve("data")), k -> null, new PrintStream(new ByteArrayOutputStream()));
        List<String> a = List.of(x.args());
        assertFalse(a.contains("--config"));
        assertEquals("http://localhost:8085", a.get(a.indexOf("--base-url") + 1));
        assertEquals("700", a.get(a.indexOf("--target-p95-ms") + 1));
        assertEquals("/actuator/health", a.get(a.indexOf("--app-ready-path") + 1));
        assertEquals("90", a.get(a.indexOf("--app-ready-timeout-s") + 1));
        String start = a.get(a.indexOf("--app-start") + 1);
        assertTrue(start.contains("-jar \"") && start.contains("shop-1.0.jar\""), start); // the space in the folder is quoted
        ChatOptions o = ChatOptions.parse(x.args(), k -> "key");
        assertTrue(o.app().need2xx());

        Files.writeString(dir.resolve("remote.yml"), "target: {mode: remote, url: 'https://staging.example.test'}\nready: {healthUrl: /health}\n");
        ChatOptions.UsageException e = assertThrows(ChatOptions.UsageException.class, () -> ConfigChat.expand(
                new String[]{"chat", "--config", "remote.yml", "--graph", "g.rl"}, dir, new AngioPaths(dir.resolve("data")), k -> null,
                new PrintStream(new ByteArrayOutputStream())));
        assertTrue(e.getMessage().contains("devbuddy test"), e.getMessage());
    }

    /** Both copies of a proof once ran the jar of the person's folder, so the fix itself never ran. */
    @Test
    void aCopyRunsItsOwnBuiltJar() throws Exception {
        Files.createDirectories(dir.resolve("app/target"));
        Files.writeString(dir.resolve("app/target/shop-1.0.jar"), "old");
        String both = "target: {mode: local, appDir: app, port: 8085}\nready: {healthUrl: /health, timeoutSeconds: 90}\ntest: {command: 'run my tests', timeoutSeconds: 77}\n";
        Files.writeString(dir.resolve("devbuddy.yml"), both + "start: {jar: 'target/*.jar', build: 'java -version', jfr: false}\n");
        Files.writeString(dir.resolve("nobuild.yml"), both + "start: {jar: 'target/*.jar', jfr: false}\n");
        Files.writeString(dir.resolve("command.yml"), both + "start: {command: 'run {jvmFlags}', jfr: false}\n");
        AngioPaths paths = new AngioPaths(dir.resolve("data"));
        Path copy = Files.createDirectories(dir.resolve("copy/target")).getParent();
        ConfigChat.Expanded x = expand("devbuddy.yml", paths);
        List<String> a = List.of(x.args());
        assertEquals("run my tests", a.get(a.indexOf("--test-cmd") + 1));
        assertEquals("77", a.get(a.indexOf("--test-timeout-s") + 1));
        assertThrows(java.io.IOException.class, () -> ConfigChat.copyWords(x, paths).in(copy), "never the old jar");
        Files.writeString(copy.resolve("target/shop-1.1.jar"), "new");
        assertTrue(ConfigChat.copyWords(x, paths).in(copy).contains(copy.resolve("target/shop-1.1.jar").toAbsolutePath().toString()));
        assertEquals("java", ConfigChat.traced(x, List.of("java.exe", "-jar", "a.jar")), "tracing: true is the default");
        org.junit.jupiter.api.Assertions.assertNull(ConfigChat.traced(null, List.of("java.exe")));
        ConfigChat.Expanded none = expand("nobuild.yml", paths);
        assertTrue(assertThrows(java.io.IOException.class, () -> ConfigChat.copyWords(none, paths).in(copy)).getMessage().contains("start.build"));
        org.junit.jupiter.api.Assertions.assertNull(ConfigChat.copyWords(expand("command.yml", paths), paths));
    }

    private ConfigChat.Expanded expand(String file, AngioPaths paths) throws Exception {
        return ConfigChat.expand(new String[]{"chat", "--config", file, "--graph", "g.rl"}, dir, paths, k -> null, new PrintStream(new ByteArrayOutputStream()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theModelRunsTheRateTestAfterTheYes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 500);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", h -> {
            h.sendResponseHeaders(200, -1);
            h.close();
        });
        server.start();
        try {
            Path graph = TestMap.writeWithRun(dir.resolve("map.rl"));
            Files.writeString(dir.resolve("devbuddy.yml"), "target: {mode: attach, port: " + server.getAddress().getPort() + "}\n"
                    + "ready: {healthUrl: /health}\nload: {targetUsers: 500, secondsBetweenClicks: 10, startRate: 25, secondsPerLevel: 5}\n"
                    + "pages: {include: ['GET /accounts']}\n");
            ScriptedLlm model = new ScriptedLlm().call("run_rate_test", Map.of())
                    .reply("Measured: the app answered 50 requests per second within the goal.");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
            FakeClock clock = new FakeClock();
            java.util.function.Function<String, BaseLlm> m = name -> model;
            ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", "AIzaSyTEST-canary-key-0000000000000000")::get,
                    new BufferedReader(new StringReader("can my app handle 500 users?\ny\n")), ps, ps, clock,
                    new AngioPaths(dir.resolve("data")), m, clock::advance, ScriptedExecutor.healthy(clock));
            int code = ChatMain.run(new String[]{"chat", "--config", dir.resolve("devbuddy.yml").toString(), "--graph", graph.toString()}, env);
            String text = out.toString(StandardCharsets.UTF_8);
            assertEquals(0, code, text);
            assertTrue(text.contains("500 people, each clicking every 10 seconds"), text);
            Map<String, Object> result = (Map<String, Object>) ScriptedLlm.lastToolResult(model.requests.get(1));
            assertEquals(true, result.get("ran"), new ObjectMapper().writeValueAsString(result));
            assertEquals("MEASURED", ((Map<String, Object>) result.get("atTarget")).get("label"));
        } finally {
            server.stop(0);
        }
    }
}
