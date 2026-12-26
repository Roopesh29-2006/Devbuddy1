package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pages that change data get no request unless named and with a test database confirmed; nothing leaves this machine. */
class WritePagesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;
    HttpServer app;
    String base;
    final ConcurrentLinkedQueue<String> seen = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void start() throws Exception {
        app = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        app.createContext("/", x -> {
            seen.add(x.getRequestMethod() + " " + x.getRequestURI().getPath());
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        app.start();
        base = "http://127.0.0.1:" + app.getAddress().getPort();
        Files.writeString(dir.resolve("requirements.txt"), "fastapi\n");
        Files.writeString(dir.resolve("main.py"), "from fastapi import FastAPI\napp = FastAPI()\n"
                + "@app.get('/a')\ndef a(): return 1\n@app.post('/a')\ndef b(): return 1\n@app.put('/a')\ndef c(): return 1\n"
                + "@app.patch('/a')\ndef d(): return 1\n@app.delete('/a/{id}')\ndef e(): return 1\n");
    }

    @AfterEach
    void stop() {
        app.stop(0);
    }

    private static JsonNode body(Map<String, Object> m) {
        return JSON.valueToTree(m);
    }

    private Map<String, Object> sweep(Map<String, Object> body) throws Exception {
        Events events = new Events();
        try (TelemetryCollector tc = new TelemetryCollector(0); UiWorkbench wb = new UiWorkbench(events, tc)) {
            wb.cloneAndAnalyze(dir.toString());
            wb.startOrAttach(true, "", base, "/");
            assertEquals(true, wb.startCheckAll(body(body), null).get("accepted"));
            long deadline = System.currentTimeMillis() + 20_000;
            while (events.of("sweep_done").isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50);
            assertFalse(events.of("sweep_done").isEmpty(), "the sweep ended");
            return events.of("sweep_done").get(0);
        }
    }

    private List<String> writesSeen() {
        return seen.stream().filter(r -> !r.startsWith("GET ")).sorted().toList();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSweepSendsGetOnlyAndListsTheRestAsSkipped() throws Exception {
        Map<String, Object> done = sweep(Map.of("baseUrl", base, "levels", List.of(1)));
        assertEquals(List.of(), writesSeen());
        assertTrue(seen.contains("GET /a"));
        assertEquals(4, done.get("skipped"));
        assertEquals(0, done.get("errors"));
        for (Map<String, Object> row : (List<Map<String, Object>>) done.get("rows")) {
            if ("GET".equals(row.get("method"))) continue;
            assertEquals("SKIPPED", row.get("status"));
            assertTrue(String.valueOf(row.get("note")).startsWith("skipped: would change data"), row.toString());
        }
    }

    @Test
    void namingAPageIsNotEnoughWithoutATestDatabase() throws Exception {
        assertEquals(4, sweep(Map.of("baseUrl", base, "levels", List.of(1), "allowWrite", List.of("POST /a"))).get("skipped"));
        assertEquals(4, sweep(Map.of("baseUrl", base, "levels", List.of(1), "testDatabase", true)).get("skipped"));
        assertEquals(List.of(), writesSeen());
    }

    /** A careless app logs out, deletes or sends on a plain GET: such pages are listed as skipped, with or without a login. */
    @Test
    @SuppressWarnings("unchecked")
    void pagesWhoseNameSaysTheyDoSomethingAreNeverOpened() throws Exception {
        Files.writeString(dir.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n@app.get('/a')\ndef a(): pass\n@app.get('/logout')\ndef b(): pass\n"
                + "@app.get('/sign-out')\ndef c(): pass\n@app.get('/items/<int:id>/delete')\ndef d(id): pass\n@app.get('/of/<int:start>')\ndef f(start): pass\n@app.post('/items/add')\ndef e(): pass\n");
        Files.writeString(dir.resolve("requirements.txt"), "flask\n");
        Files.delete(dir.resolve("main.py"));
        Map<String, Object> done = sweep(Map.of("baseUrl", base, "levels", List.of(1), "testDatabase", true, "allowWrite", List.of("POST /items/add")));
        assertTrue(seen.contains("GET /a"), seen.toString());
        assertTrue(seen.contains("GET /of/1"), "a variable's name says nothing about the page: " + seen);
        assertTrue(seen.stream().noneMatch(r -> r.matches(".*(out|delete|add)$")), seen.toString());
        assertEquals(4, done.get("mayChange"));
        assertEquals(0, done.get("errors"));
        List<Map<String, Object>> skipped = ((List<Map<String, Object>>) done.get("rows")).stream().filter(r -> "SKIPPED".equals(r.get("status"))).toList();
        assertEquals(4, skipped.size());
        for (Map<String, Object> row : skipped) assertEquals("Skipped: opening it may change something", row.get("note"), row.toString());
    }

    @Test
    void onlyTheNamedPagesGetARequest() throws Exception {
        Map<String, Object> done = sweep(Map.of("baseUrl", base, "levels", List.of(1), "testDatabase", true,
                "allowWrite", List.of("post /a", "DELETE /a/{id}")));
        assertEquals(List.of("DELETE /a/1", "POST /a"), writesSeen());
        assertEquals(2, done.get("skipped"));
    }

    /** An app failed to start, and the check went to another program of the person's at the same address. */
    @Test
    void aProgramDevBuddyIsNotConnectedToGetsNoRequest() throws Exception {
        try (TelemetryCollector tc = new TelemetryCollector(0); UiWorkbench wb = new UiWorkbench(new Events(), tc)) {
            wb.cloneAndAnalyze(dir.toString());
            seen.clear();
            JsonNode b = body(Map.of("baseUrl", base, "method", "GET", "path", "/a", "levels", List.of(1)));
            for (Map<String, Object> r : List.of(wb.startCheckAll(b, null), wb.startQuickCheck(b), wb.handleChatQuestion("test with 2 users", b))) {
                assertEquals(false, r.get("accepted"));
                assertTrue(String.valueOf(r.get("why")).startsWith("DevBuddy didn't start the program that answers"), r.toString());
            }
            assertEquals(List.of(), List.copyOf(seen));
            wb.startOrAttach(true, "", base, "/");
            Map<String, Object> other = wb.startQuickCheck(body(Map.of("baseUrl", "http://127.0.0.1:1", "path", "/a")));
            assertTrue(String.valueOf(other.get("why")).startsWith("DevBuddy is connected to"), other.toString());
        }
        assertTrue(UiWorkbench.sameAddress("http://localhost:8000/", "http://127.0.0.1:8000"));
        assertFalse(UiWorkbench.sameAddress("http://127.0.0.1:8000", "http://127.0.0.1:8123"));
    }

    @Test
    void theSweepNeverLeavesThisMachine() throws Exception {
        try (TelemetryCollector tc = new TelemetryCollector(0); UiWorkbench wb = new UiWorkbench(new Events(), tc)) {
            Map<String, Object> r = wb.startCheckAll(body(Map.of("baseUrl", "http://192.0.2.1:8080")), null);
            assertEquals(false, r.get("accepted"));
            assertTrue(String.valueOf(r.get("why")).contains("only sent to this machine"), r.toString());
            assertEquals(false, wb.state().get("checkRunning"), "a refusal does not block the next check");
        }
    }

    @Test
    void aQuickCheckAndAChatQuestionFollowTheSameRule() throws Exception {
        try (TelemetryCollector tc = new TelemetryCollector(0); UiWorkbench wb = new UiWorkbench(new Events(), tc)) {
            JsonNode b = body(Map.of("baseUrl", base, "method", "DELETE", "path", "/a/{id}", "levels", List.of(1)));
            for (Map<String, Object> r : List.of(wb.startQuickCheck(b), wb.handleChatQuestion("test with 2 users", b))) {
                assertEquals(false, r.get("accepted"));
                assertTrue(String.valueOf(r.get("why")).startsWith("DELETE /a/{id} skipped: would change data"), r.toString());
            }
            assertEquals(false, wb.state().get("checkRunning"));
        }
        assertEquals(List.of(), List.copyOf(seen));
    }

    @Test
    void readingIsAllowedAndUnknownInputAllowsNothing() {
        assertNull(WritePages.from(null).refusal("get", "/a"));
        assertNotNull(WritePages.from(null).refusal("TRACE", "/a"));
        WritePages odd = WritePages.from(body(Map.of("allowWrite", "POST /a", "testDatabase", "true")));
        assertNotNull(odd.refusal("POST", "/a"));
        assertFalse(odd.testDatabase());
    }
}
