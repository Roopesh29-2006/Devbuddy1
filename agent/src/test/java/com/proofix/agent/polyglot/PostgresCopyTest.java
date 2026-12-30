package com.proofix.agent.polyglot;

import com.proofix.agent.consistency.DatabaseReset;
import com.proofix.agent.consistency.PostgresReset;
import com.proofix.agent.consistency.PostgresSetup;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A real Flask app in its safe copy, with a private PostgreSQL server. Skipped where Flask, the driver or PostgreSQL is missing. */
class PostgresCopyTest {

    private static final String PYTHON = File.separatorChar == '\\' ? "python" : "python3";
    private static final String APP = """
            import os
            import %1$s as driver
            from flask import Flask
            app = Flask(__name__)
            URL = os.environ.get("SHOP_DB", "")
            kept = []
            def rows(sql):
                if not kept: kept.append(driver.connect(URL))
                c = kept[0].cursor()
                c.execute(sql)
                kept[0].commit() if c.description is None else None
                out = c.fetchall() if c.description else []
                kept[0].commit()
                return out
            @app.get("/")
            def home(): return str(rows("select have from stock")[0][0])
            @app.post("/buy")
            def buy():
                rows("update stock set have = have - 1")
                return str(rows("insert into sale (n) values (1) returning id")[0][0])
            def tries(what, port):
                if what == "other": driver.connect("host=127.0.0.1 port=%%d dbname=x user=x password=x connect_timeout=3" %% port)
                if what == "url": driver.connect("postgresql://x:x@127.0.0.1:%%d/x?connect_timeout=3" %% port)
                if what == "words": driver.connect(host="127.0.0.1", port=port, dbname="x", user="x", connect_timeout=3)
                if what == "name": driver.connect(host="localhost", port=port, dbname="x", user="x", connect_timeout=3)
                if what == "nothing": driver.connect(dbname="x", user="x", connect_timeout=3)
                if what == "two": driver.connect(URL + "?host=127.0.0.1,127.0.0.1&port=%%d,%%d" %% (port, port))
                if what == "class":
                    if driver.__name__ == "psycopg": driver.Connection.connect("host=127.0.0.1 port=%%d" %% port)
                    else:
                        import psycopg2.extensions
                        psycopg2.extensions.connection("host=127.0.0.1 port=%%d" %% port)
                if what == "variable": # a variable of this computer that names the server's address
                    os.environ["PGHOSTADDR"] = "127.0.0.2"
                    try: driver.connect(URL).close()
                    finally: del os.environ["PGHOSTADDR"]
                if what == "own": driver.connect(URL).close()
                if what == "sqlite":
                    import sqlite3
                    sqlite3.connect("other.db").execute("create table a(b)")
            @app.get("/try/<what>/<int:port>")
            def attempt(what, port):
                try:
                    tries(what, port)
                    return "allowed"
                except Exception as e:
                    return type(e).__name__
            """;
    private static final String FILL = """
            import app
            app.rows("create table stock (have int)")
            app.rows("insert into stock values (10)")
            app.rows("create table sale (id serial primary key, n int)")
            print("filled")
            """;

    @TempDir
    Path dir;
    private TempRepo repo;
    private final List<String> said = new ArrayList<>();
    private final List<String> asked = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    private void repo(String driver) throws Exception {
        boolean there = false;
        try {
            Process p = new ProcessBuilder(PYTHON, "-c", "import flask, sys, " + driver + "; sys.exit(sys.version_info < (3, 11))").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Python here
        }
        assumeTrue(there, "Flask with Python 3.11 and " + driver + " are not installed");
        repo = new TempRepo(dir.resolve("app"));
        repo.write("requirements.txt", "flask\n").write("app.py", APP.formatted(driver)).write("fill.py", FILL);
        repo.commit("first");
    }

    private IsolatedCopy open(PolyglotRepoService service, Map<String, String> env, String... commands) throws Exception {
        try {
            return IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo.dir), new IsolatedCopy.Request(PYTHON + " -m flask --app app run", "/", new PostgresSetup(env, List.of(commands))),
                    ask -> asked.add(ask.question()), said::add, System.getenv());
        } catch (IsolatedCopy.Refused e) {
            assumeTrue(!e.getMessage().contains("is not installed here"), e.getMessage());
            throw e;
        }
    }

    private String send(IsolatedCopy copy, String method, String path) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(copy.baseUrl() + path)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return r.body();
    }

    private void nothingLeft() throws Exception {
        for (String part : List.of("worktrees", "isolation", "postgres")) {
            Path p = dir.resolve("data").resolve(part);
            if (Files.isDirectory(p)) try (Stream<Path> all = Files.list(p)) {
                assertEquals(List.of(), all.filter(f -> !f.getFileName().toString().equals(".no-hooks")).toList());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"psycopg2", "psycopg"})
    void theCopyUsesOnlyItsPrivateServerAndGoesBackExactly(String driver) throws Exception {
        repo(driver);
        AtomicInteger reached = new AtomicInteger();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data")); ServerSocket real = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try (var s = real.accept()) {
                        reached.incrementAndGet();
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            try (IsolatedCopy copy = open(service, Map.of("SHOP_DB", "{url}"), PYTHON + " fill.py")) {
                assertTrue(asked.get(0).contains("a private PostgreSQL server") && asked.get(0).contains(PYTHON + " fill.py"), asked.toString());
                try (PostgresReset reset = copy.savePostgres()) {
                    for (int i = 0; i < 5; i++) {
                        assertEquals("10", send(copy, "GET", "/"));
                        assertEquals("1", send(copy, "POST", "/buy"), "the same number every time, round " + i);
                        assertEquals("2", send(copy, "POST", "/buy"));
                        assertEquals("8", send(copy, "GET", "/"));
                        assertTrue(reset.reset().exact());
                    }
                    copy.restart();
                    assertEquals("10", send(copy, "GET", "/"));
                    assertTrue(reset.reset().exact());
                }
                copy.check();
                assertThrows(DatabaseReset.ResetFailed.class, copy::save, "there is no SQLite database");
                String port = "/" + real.getLocalPort();
                for (String ok : List.of("own", "variable")) assertEquals("allowed", send(copy, "GET", "/try/" + ok + port), ok);
                copy.check();
                for (String no : List.of("other", "url", "words", "name", "nothing", "two", "class")) assertEquals("Refused", send(copy, "GET", "/try/" + no + port), no);
                IsolatedCopy.Refused e = assertThrows(IsolatedCopy.Refused.class, copy::check);
                assertTrue(e.getMessage().contains("another PostgreSQL server"), e.getMessage());
            }
            assertEquals(0, reached.get(), "nothing was sent to the other server");
        }
        assertEquals("", repo.git("status", "--porcelain"));
        assertFalse(said.toString().contains("app_"), said.toString());
        nothingLeft();
    }

    private String refused(Map<String, String> env, String... commands) throws Exception {
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            String why = assertThrows(IsolatedCopy.Refused.class, () -> open(service, env, commands).close()).getMessage();
            nothingLeft();
            return why;
        }
    }

    @Test
    void commandsThatFailOrMissTheServerStopTheCheck() throws Exception {
        repo("psycopg2");
        repo.write("leak.py", "import os\nraise SystemExit('bad ' + os.environ['SHOP_DB'])\n").write("empty.py", "pass\n");
        repo.commit("more");
        String why = refused(Map.of("SHOP_DB", "{url}"), PYTHON + " leak.py");
        assertTrue(why.contains("failed: bad postgresql://") && why.contains(":***@"), why);
        assertTrue(refused(Map.of("SHOP_DB", "{url}"), PYTHON + " empty.py").contains("made no table"));
        assertTrue(refused(Map.of("OTHER", "{url}"), PYTHON + " fill.py").contains("another PostgreSQL server"));
        assertTrue(refused(Map.of("SHOP_DB", "{url}"), "missing/python fill.py").contains("was not found"));
        assertTrue(refused(Map.of("SHOP_DB", "{url}"), "git status").contains("only Python commands"));
        assertTrue(refused(Map.of("SHOP_DB", "{url}"), PYTHON + " -I fill.py").contains("only Python commands"));
    }

    @Test
    void aSqliteDatabaseBesideItIsRefused() throws Exception {
        repo("psycopg2");
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data")); IsolatedCopy copy = open(service, Map.of("SHOP_DB", "{url}"), PYTHON + " fill.py")) {
            assertEquals("allowed", send(copy, "GET", "/try/sqlite/1"));
            assertTrue(assertThrows(IsolatedCopy.Refused.class, copy::savePostgres).getMessage().contains("a SQLite database too"));
        }
        nothingLeft();
    }
}
