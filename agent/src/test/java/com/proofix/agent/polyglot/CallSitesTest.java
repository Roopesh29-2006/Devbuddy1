package com.proofix.agent.polyglot;

import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Repeated queries, the line that makes them and the wait for a connection, from the traces the Python tracing writes. */
class CallSitesTest {

    @TempDir
    Path dir;

    private final StringBuilder spans = new StringBuilder();

    private static final String MS = "000000";

    private static String attribute(String k, String v) {
        return "{\"key\":\"" + k + "\",\"value\":{\"stringValue\":\"" + v + "\"}}";
    }

    private void span(String trace, int kind, int ms, String... attributes) {
        List<String> a = new ArrayList<>();
        for (int i = 0; i < attributes.length; i += 2) a.add(attribute(attributes[i], attributes[i + 1]));
        spans.append("{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{\"traceId\":\"").append(trace).append("\",\"kind\":").append(kind)
                .append(",\"startTimeUnixNano\":\"1").append(MS).append("\",\"endTimeUnixNano\":\"").append(1 + ms).append(MS)
                .append("\",\"attributes\":[").append(String.join(",", a)).append("]}]}]}]}\n");
    }

    private void calls(String trace, int n, String query, String site) {
        for (int i = 0; i < n; i++) {
            if (site == null) span(trace, 3, 1, "db.system.name", "sqlite", "devbuddy.query", query);
            else span(trace, 3, 1, "db.system.name", "sqlite", "devbuddy.query", query, "devbuddy.site", site, "devbuddy.caller", "app.py|9|page");
        }
    }

    private void request(String trace, int ms) {
        span(trace, 2, ms, "http.request.method", "GET", "http.route", "/people");
    }

    private CallSites read() throws Exception {
        Path f = dir.resolve("traces.jsonl");
        Files.writeString(f, spans);
        return CallSites.read(f, "GET", "/people");
    }

    private static List<Finding> many() {
        return List.of(new Finding(Findings.MANY_DB_CALLS, Finding.POSSIBLE_CAUSE, "old", List.of(), Map.of("callsPerRequest", 52.0)));
    }

    @Test
    void theRepeatedQueryAndItsLineAreNamed() throws Exception {
        for (String t : List.of("a", "b")) {
            calls(t, 2, "x" + t, "app.py|3|other");
            calls(t, 50, "same", "shop/app.py|37|lines");
            request(t, 100);
        }
        calls("other page", 90, "same", "app.py|1|no");
        List<Finding> f = read().refine(many(), "r");
        assertEquals(1, f.size());
        assertEquals("50 of 52 database calls per request are the same query: possible N+1 pattern (one database call per record). They are made in "
                + "`lines` (shop/app.py line 37), called from `page` (app.py line 9). The best place for a fix can be elsewhere.", f.get(0).text());
        assertEquals(50.0, f.get(0).numbers().get("repeatedCallsPerRequest"));
    }

    /** 30 different queries are many calls, but not one call per record. */
    @Test
    void differentQueriesAreNoNPlusOne() throws Exception {
        for (int i = 0; i < 30; i++) calls("a", 1, "q" + i, "app.py|3|page");
        request("a", 100);
        CallSites s = read();
        assertTrue(s.manyDifferent());
        assertEquals(List.of(), s.refine(many(), "r"));
    }

    @Test
    void severalPlacesAreListedBusiestFirst_andAnUnknownPlaceIsSaid() throws Exception {
        for (int i = 1; i <= 5; i++) calls("a", 5 + i, "q" + i, "app.py|" + i + "|f" + i);
        request("a", 100);
        String text = read().refine(many(), "r").get(0).text();
        assertTrue(text.startsWith("All 40 database calls per request are a few queries repeated many times"), text);
        assertTrue(text.indexOf("`f5` (app.py line 5)") < text.indexOf("`f4`") && text.contains("`f3`") && !text.contains("`f2`"), text);
        spans.setLength(0);
        calls("a", 20, "q", null);
        request("a", 100);
        assertTrue(read().refine(many(), "r").get(0).text().contains("couldn't find the line of your code"));
    }

    /** Traces without the extras (Node) keep the rules' own answer. */
    @Test
    void withoutTheExtrasNothingChanges() throws Exception {
        for (int i = 0; i < 52; i++) span("a", 3, 1, "db.system.name", "sqlite");
        request("a", 100);
        CallSites s = read();
        assertEquals(many(), s.refine(many(), "r"));
        assertEquals("", s.waitText());
        assertFalse(s.manyDifferent());
    }

    @Test
    void theWaitForAConnection() throws Exception {
        List<Finding> unexplained = List.of(new Finding(Findings.UNEXPLAINED_TIME, Finding.LIMIT, "old", List.of(), Map.of("unmatchedShare", 0.8)));
        calls("a", 1, "q", "app.py|3|page");
        request("a", 420);
        assertTrue(read().waitText().contains("not measured"), "unknown is said, not taken for zero");
        assertEquals(unexplained, read().refine(unexplained, "r"));
        span("a", 1, 300, "devbuddy.pool.ns", "300" + MS);
        List<Finding> f = read().refine(unexplained, "r");
        assertEquals(List.of(Findings.POOL_WAIT), f.stream().map(Finding::kind).toList(), "the wait explains the time");
        assertTrue(f.get(0).text().startsWith("Requests wait for a free database connection: about 300 ms of 420 ms per request (71%)"), f.get(0).text());
        assertEquals("", read().waitText(), "said once");

        spans.setLength(0);
        calls("a", 1, "q", "app.py|3|page");
        request("a", 5);
        span("a", 1, 2, "devbuddy.pool.ns", "2" + MS);
        assertEquals(List.of(), read().refine(List.of(), "r"), "2 ms of a 5 ms request is no problem");
        assertEquals(" Waiting for a database connection: about 2 ms per request.", read().waitText());
    }

    /** The Node side, asked directly: the same rules as Python's for what counts as the same query. */
    @Test
    void theNodeSideKnowsTheSameQuery() throws Exception {
        try {
            assumeTrue(new ProcessBuilder("node", "--version").start().waitFor() == 0, "needs Node");
        } catch (java.io.IOException e) {
            assumeTrue(false, "needs Node");
        }
        try (InputStream in = CallSites.class.getResourceAsStream("/tracing/node/devbuddy-calls.cjs")) {
            Files.copy(in, dir.resolve("devbuddy-calls.cjs"));
        }
        Files.writeString(dir.resolve("main.cjs"), """
                const assert = require("assert");
                const f = require("./devbuddy-calls.cjs").fingerprint;
                assert.equal(f("SELECT a FROM t WHERE id = 5"), f("SELECT a  FROM t WHERE id = 6"));
                assert.equal(f("SELECT a FROM t WHERE n = 'it''s -- x'"), f("SELECT a FROM t WHERE n = 'b'"));
                assert.equal(f("SELECT a FROM t WHERE id IN ($1, $2)"), f("SELECT a FROM t WHERE id IN ($1, $2, $3)"));
                assert.notEqual(f("SELECT a FROM t1"), f("SELECT a FROM t2"));
                assert.notEqual(f("SELECT a FROM t WHERE id = $1"), f("SELECT b FROM t WHERE id = $1"));
                assert.ok(!f("canary").includes("canary") && f("canary").length === 16);
                """);
        Process p = new ProcessBuilder("node", "main.cjs").directory(dir.toFile()).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), said);
    }

    /** The Python side, asked directly: what counts as the same query, which code is the app's own, and nothing of the SQL is kept. */
    @Test
    void thePythonSideFindsTheAppsOwnLine() throws Exception {
        String python = null;
        for (String name : List.of("python", "python3")) {
            try {
                if (new ProcessBuilder(name, "--version").start().waitFor() == 0) python = python == null ? name : python;
            } catch (java.io.IOException e) {
                // the next name
            }
        }
        assumeTrue(python != null, "needs Python");
        Path app = Files.createDirectories(dir.resolve("app"));
        Path pkg = Files.createDirectories(app.resolve(".venv/site-packages"));
        try (InputStream in = CallSites.class.getResourceAsStream("/tracing/python/devbuddy_calls.py")) {
            Files.copy(in, dir.resolve("devbuddy_calls.py"));
        }
        Files.writeString(pkg.resolve("lib.py"), "import sys\nimport devbuddy_calls\ndef run():\n    return devbuddy_calls.places(sys._getframe())\n");
        Files.writeString(app.resolve("shop.py"), """
                import lib
                class Basket:
                    def total(self):
                        return [lib.run() for _ in range(1)][0]
                def page():
                    return Basket().total()
                def make():
                    def inner():
                        return lib.run()
                    return inner
                """);
        Files.writeString(app.resolve("main.py"), """
                import sys
                sys.path[:0] = [r"%s", r"%s"]
                import shop
                import devbuddy_calls as d
                first, caller, template = shop.page()
                assert first[:2] == ("shop.py", 4) and first[2].split(".")[-1] == "total", first
                assert caller == ("shop.py", 6, "page"), caller
                assert not template
                assert shop.make()()[0] == ("shop.py", 9, "inner"), shop.make()()
                f = d.fingerprint
                assert f("SELECT a FROM t WHERE id = 5") == f("select a FROM t WHERE id = 6".replace("select", "SELECT"))
                assert f("SELECT a FROM t WHERE n = 'it''s -- x'") == f("SELECT a FROM  t WHERE n = 'b'")
                assert f("SELECT a FROM t WHERE id IN (%%s, %%s)") == f("SELECT a FROM t WHERE id IN (%%s, %%s, %%s)")
                assert f("SELECT a FROM t1") != f("SELECT a FROM t2")
                assert f("SELECT a FROM t WHERE id = ?") != f("SELECT b FROM t WHERE id = ?")
                assert d.debug_only("SELECT QUOTE(?)") and d.debug_only("SELECT QUOTE(?), QUOTE(?)")
                assert not d.debug_only("SELECT QUOTE(?), a FROM t") and not d.debug_only("SELECT 1")
                assert "canary" not in f("canary") and len(f("canary")) == 16
                sent, turns = [], []
                class Body:
                    def __iter__(self): return iter([b"a", b"bc"])
                    def close(self): turns.append("closed")
                class App:
                    body = Body()
                    def __call__(self, environ, start_response): return self.body
                App.__call__ = d.counted(App.__call__, lambda before: turns.append(before) or (None if before else (lambda *a: sent.append(a))))
                answer = App()({}, None)
                assert b"".join(answer) == b"abc" and not sent
                answer.close(); answer.close()
                assert turns[:3] == [True, False, "closed"] and len(sent) == 1 and sent[0][:2] == (2, 3) and sent[0][2] <= sent[0][3], (turns, sent)
                App.body = [b"x"]
                assert App()({}, None) is App.body, "one piece stays as it is"
                App.body = Body()
                assert App()({"wsgi.file_wrapper": Body}, None) is App.body, "a file stays as it is"
                import threading, time
                told = []
                def report(*a): pass
                report.worked = lambda *a: told.append(a[0])
                def busy(self, environ, start_response):
                    end = d.busy_time() + 60_000_000
                    while d.busy_time() < end: pass
                    time.sleep(0.2)
                    return self.body
                class Slow:
                    body = [b"x"]
                Slow.__call__ = d.counted(busy, lambda before: None if before else report)
                Slow()({}, None)
                assert len(told) == 1 and 60_000_000 <= told[0] < 180_000_000, ("calculating counts, sleeping doesn't", told)
                class Late(Body):
                    def close(self): pass
                Slow.body = Late()
                answer = Slow()({}, None)
                assert len(told) == 1, "not before the answer is sent"
                other = threading.Thread(target=answer.close); other.start(); other.join()
                assert len(told) == 1, "another thread's time says nothing"
                answer = Slow()({}, None); answer.close(); answer.close()
                assert len(told) == 2, told
                # SQLite works inside the app's process: the app, the database and DevBuddy each get their own part, once
                def burn(ms):
                    end = d.busy_time() + ms * 1_000_000
                    while d.busy_time() < end: pass
                class Kind:
                    database_system = "sqlite"
                class dbapi:
                    class CursorTracer:
                        _db_api_integration = Kind()
                        def traced_execution(self, cursor, query_method, *args):
                            burn(40)
                            assert query_method.__name__ == "execute"
                            return query_method(*args)
                    class TracedCursorProxy:
                        def __init__(self, cursor): self.__wrapped__, self._self_cursor_tracer = cursor, dbapi.CursorTracer()
                        def execute(self, sql): return self._self_cursor_tracer.traced_execution(self.__wrapped__, self.__wrapped__.execute, sql)
                class Cursor:
                    def __init__(self): self.rows = [(1,), (2,)]
                    def execute(self, sql): burn(100); time.sleep(0.05); return sql
                    def fetchall(self): burn(60); return "rows"
                    def fetchone(self): return self.rows.pop(0) if self.rows else None
                    def __iter__(self): return iter(["whole"])
                d.driver_calls(dbapi)
                all = []
                report.worked = lambda *a: all.append([round(x / 1e6) for x in a])
                def page(self, environ, start_response):
                    burn(80)
                    c = dbapi.TracedCursorProxy(Cursor())
                    assert c.execute("canary") == "canary" and c.fetchall() == "rows" and list(c) == [(1,), (2,)]
                    burn(80)
                    return [b"x"]
                class Shop: pass
                Shop.__call__ = d.counted(page, lambda before: None if before else report)
                Shop()({}, None); Shop()({}, None)
                for cpu, database, own in all:
                    assert 125 <= cpu <= 235 and 175 <= database <= 700 and 24 <= own <= 300, all
                assert len(all) == 2, all
                Kind.database_system = "postgresql"
                assert list(dbapi.TracedCursorProxy(Cursor())) == ["whole"], "another driver's rows are already here"
                # short work between waits, like a page with many database calls: Windows' usual clock missed 6 of 7 ms
                worked = passed = 0
                for _ in range(200):
                    before, begun = d.busy_time(), time.perf_counter_ns()
                    while time.perf_counter_ns() - begun < 500_000: pass
                    worked += d.busy_time() - before
                    passed += time.perf_counter_ns() - begun
                    time.sleep(0.001)
                assert 0.5 < worked / passed < 1.2, (worked, passed)
                print("fine")
                """.formatted(dir, pkg));
        Process p = new ProcessBuilder(python, "main.py").directory(app.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        assertEquals("fine", out.strip());
    }

    /** The time a request calculated, and the time its database calls took. */
    @Test
    void calculatingAndTheDatabase() throws Exception {
        calls("a", 3, "q", "app.py|3|page");
        request("a", 100);
        assertNull(read().work(), "not measured is not zero");
        span("a", 1, 0, "devbuddy.cpu.ns", "80" + MS, "devbuddy.db.ns", "10" + MS, "devbuddy.own.ns", "6" + MS, "devbuddy.process", "71");
        request("b", 100);
        span("b", 1, 0, "devbuddy.cpu.ns", "40" + MS, "devbuddy.db.ns", "0", "devbuddy.own.ns", "0", "devbuddy.process", "72");
        span("another page", 1, 0, "devbuddy.cpu.ns", "900" + MS, "devbuddy.process", "73");
        CallSites.Work w = read().work();
        assertEquals(new CallSites.Work(2, 60.0, 5, 3, 2), w);
        calls("c", 2, "q", "app.py|3|page");
        request("c", 100);
        span("c", 1, 0, "devbuddy.cpu.ns", "900" + MS, "devbuddy.db.ns", "0", "devbuddy.own.ns", "0", "devbuddy.process", "72");
        w = read().work();
        assertEquals(2, w.requests(), "a driver whose time is unknown: its work may be in the calculating, so that isn't used");
        assertEquals(60.0, w.cpuMs());
    }

    private void sent(String trace, int pieces, int bytes, int ms, int total) {
        span(trace, 1, 0, "devbuddy.sent.pieces", "" + pieces, "devbuddy.sent.bytes", "" + bytes, "devbuddy.sent.ns", ms + MS, "devbuddy.sent.total.ns", total + MS);
    }

    @Test
    void anAnswerSentInTinyPiecesIsNamedFirstWhenItTakesMostOfTheTime() throws Exception {
        request("a", 500);
        calls("a", 52, "q", "app.py|7|names");
        sent("a", 12504, 12504, 1600, 2100);
        List<Finding> f = read().refine(many(), "run");
        assertEquals(List.of(Findings.SMALL_PIECES, Findings.MANY_DB_CALLS), f.stream().map(Finding::kind).toList());
        assertEquals("The answer leaves in about 12504 pieces of about 1 byte each. Sending them takes about 1600 of 2100 ms per request. "
                + "Sending the answer in one piece, or in larger pieces, avoids that.", f.get(0).text());
    }

    @Test
    void aSmallerShareComesAfterTheBiggerCause() throws Exception {
        request("a", 500);
        calls("a", 52, "q", "app.py|7|names");
        sent("a", 1000, 1000, 150, 500);
        assertEquals(List.of(Findings.MANY_DB_CALLS, Findings.SMALL_PIECES), read().refine(many(), "run").stream().map(Finding::kind).toList());
    }

    @Test
    void normalAnswersAreNotBlamed() throws Exception {
        request("a", 500);
        for (int[] s : new int[][]{{1, 90_000, 300, 500}, {300, 3_000_000, 300, 500}, {5000, 5000, 5, 500}, {5000, 5000, 15, 20}}) {
            sent("a", s[0], s[1], s[2], s[3]);
            assertTrue(read().refine(List.of(), "run").isEmpty(), java.util.Arrays.toString(s));
        }
    }
}
