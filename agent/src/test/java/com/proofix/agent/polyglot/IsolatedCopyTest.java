package com.proofix.agent.polyglot;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.consistency.DatabaseReset;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.polyglot.PolyglotAnalyzer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A real Flask app that writes, in its safe copy. Skipped where Flask is not installed; nothing is downloaded. */
class IsolatedCopyTest {

    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final String PYTHON = WINDOWS ? "python" : "python3";
    private static final String APP = """
            import os, socket, sqlite3, subprocess, sys
            from flask import Flask
            app = Flask(__name__)
            DB = %s
            HOME = %s
            def rows(sql, *a):
                c = sqlite3.connect(DB)
                try:
                    with c:
                        return c.execute(sql, a).fetchall()
                finally:
                    c.close()
            @app.get("/")
            def home(): return str(rows("select stock from item")[0][0])
            @app.post("/buy")
            def buy():
                rows("update item set stock = stock - 1")
                return "ok"
            @app.get("/print/<path:what>")
            def say(what):
                print("the app says", what, flush=True)
                return "ok"
            def tries(what, port):
                if what == "network": socket.create_connection(("127.0.0.1", port), 2)
                if what == "remote": socket.socket().connect(("192.0.2.1", 80))
                if what == "udp": socket.socket(socket.AF_INET, socket.SOCK_DGRAM).sendto(b"x", ("127.0.0.1", port))
                if what == "database": sqlite3.connect(os.path.join(HOME, "app.db"))
                if what == "uri": sqlite3.connect("file:" + os.path.join(HOME, "app.db").replace(os.sep, "/") + "?mode=rw", uri=True)
                if what == "attach": sqlite3.connect(DB).execute("attach ? as other", (os.path.join(HOME, "app.db"),))
                if what == "write": open(os.path.join(HOME, "app.py"), "a").write("x")
                if what == "delete": os.remove(os.path.join(HOME, "app.py"))
                if what == "rename": os.rename("app.py", os.path.join(HOME, "moved.py"))
                if what == "folder": os.mkdir(os.path.join(HOME, "new"))
                if what == "program": subprocess.run(["git", "--version"])
                if what == "shell": os.system("echo x")
                if what == "unguarded": subprocess.run([sys.executable, "-I", "-c", "pass"])
                if what == "unguarded-env": subprocess.run([sys.executable, "-c", "pass"], env={})
                if what == "driver": import psycopg2
                if what == "own-file": open("note.txt", "w").write("x")
                if what == "python": subprocess.run([sys.executable, "-c", "pass"], check=True)
                if what == "socketpair": socket.socketpair()
            @app.get("/try/<what>/<int:port>")
            def attempt(what, port):
                try:
                    tries(what, port)
                    return "allowed"
                except Exception as e:
                    return type(e).__name__
            """;

    @TempDir
    Path dir;
    private TempRepo repo;
    private final List<String> said = new ArrayList<>();
    private final List<String> asked = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void needFlask() {
        boolean there = false;
        try {
            Process p = new ProcessBuilder(PYTHON, "-c", "import flask, sys; sys.exit(sys.version_info < (3, 11))").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Python here
        }
        assumeTrue(there, "Flask with Python 3.11 is not installed");
    }

    private static String python(Path p) {
        return "r'" + p + "'";
    }

    private void repo(String database) throws Exception {
        repo = new TempRepo(dir.resolve("app"));
        repo.write("requirements.txt", "flask\n").write("app.py", APP.formatted(database, python(repo.dir))).write(".gitignore", "*.db\n.env\n").write(".env", "SECRET_KEY=canary-secret\n");
        assertEquals(0, new ProcessBuilder(PYTHON, "-c", "import sqlite3,sys; c=sqlite3.connect(sys.argv[1]); c.execute('create table item(stock)'); "
                + "c.execute('insert into item values (10)'); c.commit()", repo.dir.resolve("app.db").toString()).start().waitFor());
        repo.commit("first");
    }

    private IsolatedCopy open(PolyglotRepoService service, String command, Approver approver) throws Exception {
        return IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo.dir), new IsolatedCopy.Request(command, "/"), approver, said::add, System.getenv());
    }

    private IsolatedCopy open(PolyglotRepoService service) throws Exception {
        return open(service, PYTHON + " -m flask --app app run --host 0.0.0.0 --port 5000", ask -> asked.add(ask.question()));
    }

    private String send(IsolatedCopy copy, String method, String path) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(copy.baseUrl() + path)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return r.body();
    }

    /** Every file of the person's folder, with a checksum; the git folder only by its branches and worktrees. */
    private Map<String, String> folder() throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> all = Files.walk(repo.dir)) {
            for (Path f : all.filter(Files::isRegularFile).filter(f -> !f.startsWith(repo.dir.resolve(".git"))).toList()) {
                out.put(repo.dir.relativize(f).toString(), Files.getLastModifiedTime(f) + " " + java.util.Arrays.hashCode(Files.readAllBytes(f)));
            }
        }
        out.put("git", repo.git("worktree", "list") + repo.git("branch", "-a") + repo.git("status", "--porcelain"));
        return out;
    }

    private void nothingLeft() throws Exception {
        for (String part : List.of("worktrees", "isolation")) {
            Path p = dir.resolve("data").resolve(part);
            if (Files.isDirectory(p)) try (Stream<Path> all = Files.list(p)) {
                assertEquals(List.of(), all.filter(f -> !f.getFileName().toString().equals(".no-hooks")).toList());
            }
        }
    }

    @Test
    void writesStayInTheCopyAndItsDatabaseGoesBackWhileTheAppRuns() throws Exception {
        repo("'app.db'");
        Map<String, String> before = folder();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            Path root;
            try (IsolatedCopy copy = open(service); DatabaseReset reset = copy.save()) {
                root = copy.root();
                assertTrue(copy.baseUrl().startsWith("http://127.0.0.1:"));
                assertEquals(1, copy.databases().size());
                assertTrue(asked.get(0).contains(".env, app.db") && !asked.get(0).contains("canary"), asked.toString());
                for (int i = 0; i < 10; i++) {
                    assertEquals("10", send(copy, "GET", "/"));
                    send(copy, "POST", "/buy");
                    send(copy, "POST", "/buy");
                    assertEquals("8", send(copy, "GET", "/"));
                    reset.reset();
                    assertTrue(reset.unchanged());
                }
                send(copy, "POST", "/buy");
                try (DatabaseReset later = copy.save()) { // a second saved state leaves the first alone
                    send(copy, "POST", "/buy");
                    later.reset();
                    assertEquals("9", send(copy, "GET", "/"));
                }
                reset.reset();
                assertEquals("10", send(copy, "GET", "/"));
                copy.restart();
                assertEquals("10", send(copy, "GET", "/"));
                copy.check();
                assertEquals(List.of(), copy.blocked());
                assertEquals(before.get("app.db"), folder().get("app.db"), "the real database, while the copy runs");
            }
            assertFalse(Files.exists(root));
        }
        assertEquals(before, folder());
        nothingLeft();
    }

    /** The app prints it before DevBuddy has read it, then again, written in other ways, and after a new start. */
    @Test
    void whatTheAppGaveACustomerIsNotInTheLogOfWhatItPrints() throws Exception {
        repo("'app.db'");
        String token = "CANARY/tok3n+Zq8Wv5Lm";
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            try (IsolatedCopy copy = open(service)) {
                send(copy, "GET", "/print/early-" + token);
                copy.hide(token);
                copy.hide("ok"); // too short for a secret
                send(copy, "GET", "/print/later-" + token);
                send(copy, "GET", "/print/escaped-" + java.net.URLEncoder.encode(java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8));
                copy.restart();
                send(copy, "GET", "/print/again-" + token);
            }
        }
        String logs = "";
        try (Stream<Path> all = Files.walk(dir.resolve("data"))) {
            for (Path f : all.filter(Files::isRegularFile).toList()) {
                String text = new String(Files.readAllBytes(f), java.nio.charset.StandardCharsets.ISO_8859_1);
                assertFalse(text.contains("tok3n"), f + "\n" + text);
                if (f.getFileName().toString().endsWith(".log")) logs += text;
            }
        }
        for (String x : List.of("early-***", "later-***", "escaped-***", "again-***")) assertTrue(logs.contains("the app says " + x), x + " in\n" + logs);
        assertTrue(said.stream().noneMatch(s -> s.contains("could not clean")), said.toString());
    }

    @Test
    void itTellsWhichTablesAreReadOnlyWhenAskedTo() throws Exception {
        repo("'app.db'");
        String command = PYTHON + " -m flask --app app run --port 5000";
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            try (IsolatedCopy copy = IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo.dir), new IsolatedCopy.Request(command, "/", null, true), q -> true, said::add, System.getenv())) {
                for (int i = 0; i < 3; i++) { // the same statement each time
                    Thread.sleep(60);
                    java.util.Set<String> before = copy.reads();
                    send(copy, "GET", "/");
                    java.util.Set<String> now = copy.reads();
                    now.removeAll(before);
                    assertEquals(List.of("item"), now.stream().map(x -> x.substring(x.indexOf('\t') + 1)).distinct().toList(), "round " + i);
                }
                assertEquals("10", send(copy, "GET", "/"));
                send(copy, "POST", "/buy");
                assertEquals("9", send(copy, "GET", "/"));
                copy.check();
            }
            try (IsolatedCopy copy = open(service, command, q -> true)) {
                send(copy, "GET", "/");
                assertEquals(java.util.Set.of(), copy.reads());
            }
        }
    }

    @Test
    void everythingRealIsOutOfReach() throws Exception {
        repo("'app.db'");
        Map<String, String> before = folder();
        AtomicInteger reached = new AtomicInteger();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"));
             ServerSocket real = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try (var s = real.accept()) {
                        reached.incrementAndGet();
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            try (IsolatedCopy copy = open(service)) {
                String port = "/" + real.getLocalPort();
                for (String ok : List.of("own-file", "python", "socketpair")) assertEquals("allowed", send(copy, "GET", "/try/" + ok + port), ok);
                copy.check();
                assertEquals("ImportError", send(copy, "GET", "/try/driver" + port));
                assertEquals("OperationalError", send(copy, "GET", "/try/attach" + port));
                for (String no : List.of("network", "remote", "udp", "write", "delete", "rename", "folder", "program", "shell", "unguarded", "unguarded-env")) {
                    assertEquals("Refused", send(copy, "GET", "/try/" + no + port), no);
                }
                copy.check(); // it still uses only its own database
                List<String> blocked = copy.blocked();
                assertTrue(blocked.contains("network: this computer, port " + real.getLocalPort()) && blocked.contains("network: another computer, port 80"), blocked.toString());
                assertTrue(blocked.contains("driver: psycopg2") && blocked.contains("program: git"), blocked.toString());
                for (String no : List.of("database", "uri")) assertEquals("Refused", send(copy, "GET", "/try/" + no + port), no);
                assertThrows(IsolatedCopy.Refused.class, copy::check, "an app that wants the real database is not checked any further");
                assertThrows(IsolatedCopy.Refused.class, copy::save);
            }
        }
        assertEquals(0, reached.get());
        assertEquals(before, folder());
        nothingLeft();
    }

    private void refused(String command, String words) throws Exception {
        Map<String, String> before = folder();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            IsolatedCopy.Refused e = assertThrows(IsolatedCopy.Refused.class, () -> open(service, command, ask -> true).close());
            assertTrue(e.getMessage().contains(words), e.getMessage() + said);
            assertFalse(e.getMessage().contains("canary"));
        }
        assertEquals(before, folder());
        nothingLeft();
    }

    private static final String RUN = PYTHON + " -m flask --app app run";

    @Test
    void aFullPathToTheRealDatabaseIsRefused() throws Exception {
        repo("os.path.join(" + python(dir.resolve("app")) + ", 'app.db')");
        refused(RUN, "tried to open a database outside itself");
    }

    @Test
    void anAppWithoutASqliteDatabaseIsRefused() throws Exception {
        repo("':memory:'");
        refused(RUN, "hasn't opened a SQLite database");
    }

    @Test
    void commandsThatCannotBeWatchedAreRefused() throws Exception {
        repo("'app.db'");
        refused(PYTHON + " -I -m flask --app app run", "couldn't confirm");
        refused(PYTHON + " app.py", "flask run");
        assertTrue(IsolatedCopy.skipsGuard(List.of("python3.12", "-uE", "manage.py")));
        assertFalse(IsolatedCopy.skipsGuard(List.of("python", "-u", "-m", "flask", "-E")));
    }

    @Test
    void uncommittedChangesOrANoMakeNothing() throws Exception {
        repo("'app.db'");
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            assertThrows(IsolatedCopy.Refused.class, () -> open(service, RUN, ask -> false));
            assertThrows(IsolatedCopy.Refused.class, () -> open(service, RUN, null));
            nothingLeft();
        }
        // the files of DevBuddy's own setup don't count, a file of the app next to them does
        Files.createDirectories(repo.dir.resolve(".claude/skills/check-my-app"));
        for (String f : List.of(".mcp.json", "CLAUDE.md", "devbuddy.yml", ".claude/settings.local.json", ".claude/skills/check-my-app/SKILL.md")) Files.writeString(repo.dir.resolve(f), "{}\n");
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            String no = assertThrows(IsolatedCopy.Refused.class, () -> open(service, RUN, ask -> false)).getMessage();
            assertTrue(no.contains("you said no"), no);
            Map<String, String> other = new java.util.TreeMap<>(System.getenv());
            other.put("GIT_TEST_ASSUME_DIFFERENT_OWNER", "1");
            String owner = assertThrows(IsolatedCopy.Refused.class, () -> IsolatedCopy.open(service, PolyglotAnalyzer.analyze(repo.dir), new IsolatedCopy.Request(RUN, "/"), ask -> true, said::add, other)).getMessage();
            assertTrue(owner.contains("another user of this computer owns it") && !owner.contains("not in a git repository"), owner);
        }
        assertTrue(IsolatedCopy.setup("my app/.claude/", "my app") && IsolatedCopy.setup("\"my app/.mcp.json\"", "my app") && IsolatedCopy.setup(".claude/", "my app"));
        for (String f : List.of("other/.mcp.json", "app.py", "my app/claude/x.py", ".mcp.json -> app.py", ".claudex/a.py")) assertFalse(IsolatedCopy.setup(f, "my app"), f);
        Files.writeString(repo.dir.resolve("app.py"), "\n# more\n", java.nio.file.StandardOpenOption.APPEND);
        refused(RUN, "uncommitted changes");
    }

    @Test
    void theCopyListensOnThisComputerOnly() {
        assertEquals(List.of("flask", "--app", "x", "run", "--host", "127.0.0.1", "--port", "7001", "--debug"),
                IsolatedCopy.onPort(List.of("flask", "--app", "x", "run", "-h", "0.0.0.0", "--port=5000", "--debug"), 7001));
        assertEquals(List.of("python", "manage.py", "runserver", "127.0.0.1:7001", "--noreload"),
                IsolatedCopy.onPort(List.of("python", "manage.py", "runserver", "0.0.0.0:8000", "--noreload"), 7001));
        assertEquals(List.of("python", "manage.py", "runserver", "127.0.0.1:7001"), IsolatedCopy.onPort(List.of("python", "manage.py", "runserver"), 7001));
    }
}
