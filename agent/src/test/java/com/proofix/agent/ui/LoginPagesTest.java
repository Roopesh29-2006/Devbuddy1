package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proofix.agent.polyglot.LoginGate;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A login redirect is never load-tested or timed as if it were the page; Java repos keep their old rules. */
class LoginPagesTest {

    @TempDir
    Path dir;
    HttpServer app;
    String base;
    final AtomicInteger redirects = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        app = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        app.createContext("/", x -> {
            boolean open = x.getRequestURI().getPath().equals("/open");
            if (!open) {
                redirects.incrementAndGet();
                x.getResponseHeaders().add("Location", "/accounts/login/?next=/");
            }
            x.sendResponseHeaders(open ? 200 : 302, -1);
            x.close();
        });
        app.start();
        base = "http://127.0.0.1:" + app.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        app.stop(0);
    }

    private Map<String, Object> run(String done, java.util.function.Consumer<UiWorkbench> what) throws Exception {
        Events events = new Events();
        try (TelemetryCollector tc = new TelemetryCollector(0); UiWorkbench wb = new UiWorkbench(events, tc)) {
            wb.cloneAndAnalyze(dir.toString());
            wb.startOrAttach(true, "", base, "/open");
            what.accept(wb);
            long deadline = System.currentTimeMillis() + 20_000;
            while (events.of(done).isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50);
            assertFalse(events.of(done).isEmpty(), done);
            return events.of(done).get(0);
        }
    }

    private Map<String, Object> body(Object... more) {
        Map<String, Object> m = new java.util.HashMap<>(Map.of("baseUrl", base, "levels", List.of(1)));
        for (int i = 0; i < more.length; i += 2) m.put((String) more[i], more[i + 1]);
        return m;
    }

    private void flask() throws Exception {
        Files.writeString(dir.resolve("requirements.txt"), "flask\n");
        Files.writeString(dir.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n@app.get('/a')\ndef a(): pass\n"
                + "@app.get('/b')\ndef b(): pass\n@app.get('/open')\ndef c(): pass\n");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSweepSaysThatMostPagesNeedLogin() throws Exception {
        flask();
        Map<String, Object> done = run("sweep_done", wb -> wb.startCheckAll(new ObjectMapper().valueToTree(body()), null));
        assertEquals("2 pages need a login. Use a test account?", done.get("loginNote"));
        assertEquals(true, done.get("canLogIn"));
        assertEquals(2, done.get("authRequired"));
        assertEquals(2, redirects.get(), "one look at each, no load");
        for (Map<String, Object> r : (List<Map<String, Object>>) done.get("rows")) {
            if (r.containsKey("login")) assertEquals(0.0, r.get("p95Ms"));
        }
    }

    @Test
    void oneCheckOfALoginPageSendsNoLoad() throws Exception {
        flask();
        Map<String, Object> done = run("quick_check_done", wb -> wb.startQuickCheck(
                new ObjectMapper().valueToTree(body("method", "GET", "path", "/a"))));
        assertEquals(LoginGate.ONE, done.get("error"));
        assertEquals(1, redirects.get());
    }

    @Test
    void aJavaRepoGetsTheSameRules() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), "<project><artifactId>spring-boot-starter-web</artifactId></project>");
        Path c = Files.createDirectories(dir.resolve("src/main/java/x")).resolve("A.java");
        Files.writeString(c, "package x;\npublic class A {\n@GetMapping(\"/a\")\npublic String a() { return \"\"; }\n}\n");
        Map<String, Object> done = run("sweep_done", wb -> wb.startCheckAll(new ObjectMapper().valueToTree(body()), null));
        assertEquals("1 page needs a login. Use a test account?", done.get("loginNote"));
        assertEquals(1, done.get("authRequired"));
        assertEquals(1, redirects.get(), "one look, no load");
    }

    @Test
    @SuppressWarnings("unchecked")
    void pagesThatNeedANameUseRealLinksAndNeverCountAsErrorsWithoutOne() throws Exception {
        java.util.Set<String> asked = java.util.concurrent.ConcurrentHashMap.newKeySet();
        app.removeContext("/");
        app.createContext("/", x -> {
            String p = x.getRequestURI().getPath();
            asked.add(p);
            byte[] page = p.equals("/open") ? "<a href='/shop/blue/'>s</a>".getBytes() : "ok".getBytes();
            boolean known = p.equals("/open") || p.equals("/shop/blue/");
            x.getResponseHeaders().add("Content-Type", "text/html");
            x.sendResponseHeaders(known ? 200 : 404, page.length);
            x.getResponseBody().write(page);
            x.close();
        });
        Files.writeString(dir.resolve("requirements.txt"), "flask\n");
        Files.writeString(dir.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n@app.get('/open')\ndef c(): pass\n"
                + "@app.get('/shop/<name>/')\ndef a(name): pass\n@app.get('/person/<int:id>')\ndef b(id): pass\n@app.get('/gone')\ndef d(): pass\n");
        Map<String, Object> done = run("sweep_done", wb -> wb.startCheckAll(new ObjectMapper().valueToTree(body()), null));
        Map<Object, Object> status = new java.util.HashMap<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) done.get("rows")) status.put(r.get("path"), r.get("status"));
        assertEquals(Map.of("/open", "PASS", "/shop/blue/", "PASS", "/person/1", UiWorkbench.NO_ADDRESS, "/gone", "NOT_FOUND"), status);
        assertEquals(1, done.get("noAddress"));
        assertEquals(1, done.get("errors"));
        assertFalse(asked.contains("/shop/1/"), "the made-up address isn't tried when a real one is known");
    }
}
