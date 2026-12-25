package com.proofix.agent.polyglot;

import com.proofix.agent.findings.Findings;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.angio.LiveSettings;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import com.proofix.runner.polyglot.PolyglotEndpoint;
import com.proofix.runner.polyglot.RepoAnalysis;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A Quick Check of a Python app gets its findings from the traces the app leaves, by the rules used for Java. */
class TracedCheckTest {

    @TempDir
    Path dir;

    private PolyglotRepoService.QuickCheckResult result;

    /** What DevBuddy's Python and Node exporters write for one request. */
    private static String line(int n, String route, String db, int calls) {
        String trace = String.format("%032x", n + 1);
        long start = System.currentTimeMillis() * 1_000_000L;
        StringBuilder s = new StringBuilder("{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[");
        for (int i = 0; i < calls; i++) {
            s.append(String.format("{\"traceId\":\"%s\",\"spanId\":\"%016x\",\"parentSpanId\":\"%016x\",\"kind\":3,\"startTimeUnixNano\":\"%d\","
                    + "\"endTimeUnixNano\":\"%d\",\"attributes\":[{\"key\":\"db.system.name\",\"value\":{\"stringValue\":\"%s\"}}]},",
                    trace, i + 2, 1, start + i * 100_000L, start + i * 100_000L + 50_000, db));
        }
        return s.append(String.format("{\"traceId\":\"%s\",\"spanId\":\"%016x\",\"parentSpanId\":\"\",\"kind\":2,\"startTimeUnixNano\":\"%d\","
                + "\"endTimeUnixNano\":\"%d\",\"attributes\":[{\"key\":\"http.request.method\",\"value\":{\"stringValue\":\"GET\"}},"
                + "{\"key\":\"http.route\",\"value\":{\"stringValue\":\"%s\"}}]}", trace, 1, start, start + 5_000_000, route))
                .append("]}]}]}\n").toString();
    }

    private InsideLook.Seen check(int calls) throws Exception {
        return check("postgresql", calls, Map.of("requirements.txt", "flask\npsycopg2-binary\n"));
    }

    private InsideLook.Seen check(String db, int calls, Map<String, String> files) throws Exception {
        Path repo = Files.createDirectories(dir.resolve("repo"));
        for (Map.Entry<String, String> f : files.entrySet()) Files.writeString(repo.resolve(f.getKey()), f.getValue());
        Files.writeString(repo.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n@app.get(\"/people/<int:n>\")\ndef people(n):\n    return {}\n");
        RepoAnalysis analysis = PolyglotAnalyzer.analyze(repo)
                .withPages(List.of(new PolyglotEndpoint("GET", "/people/<int:n>", "", 0, "flask", "")), RepoAnalysis.FROM_RUNNING_APP);
        Path begins = dir.resolve("check.round");
        AngioPaths paths = new AngioPaths(dir.resolve("data"));
        Files.createDirectories(paths.live());
        Files.writeString(paths.live().resolve(LiveSettings.AGENT_SETTINGS), LiveSettings.agentSettingsJson(0.05));

        AtomicInteger n = new AtomicInteger();
        HttpServer app = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        app.createContext("/", x -> {
            int i = n.incrementAndGet();
            if (calls >= 0 && i % 20 == 0) {
                synchronized (n) {
                    Files.write(paths.liveTraces(), line(i, "/people/<int:n>", db, calls).getBytes(StandardCharsets.US_ASCII),
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
            }
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        app.start();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("ws"))) {
            InsideLook look = InsideLook.on(paths, analysis, begins);
            PolyglotRepoService.QuickCheckResult r = service.runQuickCheck(new PolyglotRepoService.QuickCheckRequest(
                    "http://127.0.0.1:" + app.getAddress().getPort(), "GET", "/people/<int:n>", null, List.of(2), 1), null,
                    look.open("GET", "/people/<int:n>"));
            result = r;
            assertTrue(r.totalRequests() > 20);
            assertTrue(Files.isRegularFile(begins), "the app is told that a check begins");
            return look.seen();
        } finally {
            app.stop(0);
        }
    }

    @Test
    void manyDatabaseCallsAreFoundByTheSameRule() throws Exception {
        InsideLook.Seen seen = check(21);
        assertEquals(List.of(Findings.MANY_DB_CALLS), seen.findings().stream().map(f -> f.kind()).toList(), seen.text());
        assertTrue(seen.text().contains("about 21 database calls each"), seen.text());
        assertTrue(seen.text().contains("per people - possible N+1 pattern"), "the variable part is not a word: " + seen.text());
        assertTrue(result.summaryText().contains("Each people made 21 database calls."), "the summary knows the count too: " + result.summaryText());
        assertFalse(result.summaryText().contains("could not be counted"), result.summaryText());
        assertTrue(seen.problem());
        assertEquals("FAST ENOUGH, BUT POSSIBLE PROBLEM FOUND", result.labelled(60_000, seen.problem()).verdict());
        assertEquals("SLOWER THAN THE TARGET, POSSIBLE PROBLEM FOUND", result.labelled(0, seen.problem()).verdict());
    }

    @Test
    void sqliteCallsCountForPython() throws Exception {
        InsideLook.Seen seen = check("sqlite", 21, Map.of("requirements.txt", "flask\n", "db.py", "import sqlite3\n"));
        assertEquals(List.of(Findings.MANY_DB_CALLS), seen.findings().stream().map(f -> f.kind()).toList(), seen.text());
    }

    /** The findings of a Java app on SQLite are what they were: its calls match nothing on the map. */
    @Test
    void sqliteChangesNothingForJava() throws Exception {
        InsideLook.Seen seen = check("sqlite", 21, Map.of("pom.xml", """
                <project><modelVersion>4.0.0</modelVersion><groupId>a</groupId><artifactId>b</artifactId><version>1</version>
                <dependencies><dependency><groupId>org.xerial</groupId><artifactId>sqlite-jdbc</artifactId><version>3.46.0.0</version></dependency></dependencies>
                </project>""", "db.py", "import sqlite3\n"));
        assertEquals(List.of(), seen.findings().stream().map(f -> f.kind()).filter(k -> !k.equals(Findings.UNEXPLAINED_TIME)).toList(), seen.text());
    }

    @Test
    void callsThatLeaveNoTraceAreNeverCalledZero() throws Exception {
        String text = check("mysql", 0, Map.of("requirements.txt", "flask\nmysqlclient\n")).text();
        assertTrue(text.contains("through mysqlclient, and DevBuddy can't see those calls yet") && !text.contains("no database calls"), text);
        org.junit.jupiter.api.Assertions.assertEquals("Prisma", TracedCheck.unseen("typescript", "pg, Prisma"));
        org.junit.jupiter.api.Assertions.assertNull(TracedCheck.unseen("python", "sqlite3"));
        org.junit.jupiter.api.Assertions.assertNull(TracedCheck.unseen("javascript", "pg"));
    }

    @Test
    void fewCallsGiveNoCause() throws Exception {
        InsideLook.Seen seen = check(2);
        assertEquals(List.of(), seen.findings());
        assertTrue(seen.text().contains("No known cause"), seen.text());
        assertFalse(seen.problem());
        assertEquals("HEALTHY", result.labelled(60_000, false).verdict());
        assertEquals("SLOWER THAN THE TARGET", result.labelled(0, false).verdict());
    }

    @Test
    void withoutTracesItIsTimingOnly() throws Exception {
        InsideLook.Seen seen = check(-1);
        assertEquals(List.of(), seen.findings());
        assertTrue(seen.text().startsWith("Timing only: none of the "), seen.text());
        assertTrue(result.summaryText().contains("could not be counted"), result.summaryText());
        InsideLook off = InsideLook.off("some reason");
        off.open("GET", "/");
        assertEquals("Timing only: some reason. DevBuddy doesn't guess a cause.", off.seen().text());
    }

    @Test
    void anAddressFindsItsPage() {
        PolyglotEndpoint one = new PolyglotEndpoint("GET", "/people/<int:id>/", "", 0, "django", "");
        PolyglotEndpoint two = new PolyglotEndpoint("GET", "/people/new/", "", 0, "django", "");
        PolyglotEndpoint node = new PolyglotEndpoint("GET", "/api/:kind/:id", "", 0, "express", "");
        List<PolyglotEndpoint> pages = List.of(one, two, node);
        assertEquals(one, TracedCheck.page(pages, "GET", "/people/7/"));
        assertEquals(two, TracedCheck.page(pages, "GET", "/people/new/"));
        assertEquals(node, TracedCheck.page(pages, "get", "/api/a/1?x=2"));
        assertNull(TracedCheck.page(pages, "GET", "/people/7"), "another address: the slash counts");
        assertNull(TracedCheck.page(pages, "POST", "/people/7/"));
        assertFalse(TracedCheck.timingOnly("x").isEmpty());
    }

    /** FlaskBB has every page twice: with and without the name in its address. */
    @Test
    void theTextInsideAPartCounts() {
        PolyglotEndpoint plain = new PolyglotEndpoint("GET", "/forum/<int:id>", "", 0, "flask", "");
        PolyglotEndpoint named = new PolyglotEndpoint("GET", "/forum/<int:id>-<slug>", "", 0, "flask", "");
        PolyglotEndpoint file = new PolyglotEndpoint("GET", "/file/{name}.{kind}", "", 0, "fastapi", "");
        List<PolyglotEndpoint> pages = List.of(plain, named, file);
        assertEquals(plain, TracedCheck.page(pages, "GET", "/forum/1"));
        assertEquals(named, TracedCheck.page(pages, "GET", "/forum/1-general-talk"));
        assertNull(TracedCheck.page(pages, "GET", "/forum/general"));
        assertEquals(file, TracedCheck.page(pages, "GET", "/file/a.txt"));
        assertNull(TracedCheck.page(pages, "GET", "/file/a"));
    }

    /** Wagtail and other content systems have one page for every address below it. */
    @Test
    void aCatchAllPageComesLast() {
        PolyglotEndpoint all = new PolyglotEndpoint("GET", "/<path:value>", "", 0, "django", "");
        PolyglotEndpoint docs = new PolyglotEndpoint("GET", "/docs/<path:file>", "", 0, "django", "");
        PolyglotEndpoint one = new PolyglotEndpoint("GET", "/docs/<int:id>", "", 0, "django", "");
        List<PolyglotEndpoint> pages = List.of(all, docs, one, all);
        for (String a : List.of("/", "/breads/", "/breads/rye/dark/?page=2")) assertEquals(all, TracedCheck.page(pages, "GET", a), a);
        assertEquals(docs, TracedCheck.page(pages, "GET", "/docs/a/b.pdf"), "the more exact one");
        assertEquals(one, TracedCheck.page(pages, "GET", "/docs/7"));
        assertNull(TracedCheck.page(List.of(docs), "GET", "/other/a"));
    }

    /** "/topic/:tid/:slug?" and "/topic/:topic_id/:slug?" look the same from outside; only the app knows which one answers. */
    @Test
    void theAppsTraceSaysWhichOfTwoPagesAnswers(@TempDir Path ws) throws Exception {
        AngioPaths where = new AngioPaths(ws.resolve("data"));
        Path live = where.liveTraces();
        Files.createDirectories(live.getParent());
        java.util.concurrent.atomic.AtomicReference<String> names = new java.util.concurrent.atomic.AtomicReference<>("/topic/:topic_id/:slug?");
        com.sun.net.httpserver.HttpServer app = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 4);
        app.createContext("/", x -> {
            StringBuilder line = new StringBuilder();
            for (String n : names.get().split(" ")) line.append("{\"key\":\"http.route\",\"value\":{\"stringValue\":\"").append(n).append("\"}}");
            Files.writeString(live, line + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        app.start();
        try {
            String base = "http://127.0.0.1:" + app.getAddress().getPort();
            List<PolyglotEndpoint> fit = List.of(route("/topic/:tid/:slug?"), route("/topic/:topic_id/:slug?"));
            assertEquals(2, TracedCheck.fitting(fit, "GET", "/topic/2").size());
            assertEquals("/topic/:topic_id/:slug?", TracedCheck.answering(where, fit, base, "/topic/2", ws.resolve("begins")).path());
            names.set("/topic/:tid/:slug? /topic/:topic_id/:slug?");
            org.junit.jupiter.api.Assertions.assertNull(TracedCheck.answering(where, fit, base, "/topic/2", ws.resolve("begins")), "two names: no guess");
        } finally {
            app.stop(0);
        }
    }

    private static PolyglotEndpoint route(String path) {
        return new PolyglotEndpoint("GET", path, "", 0, "express", "");
    }
}
