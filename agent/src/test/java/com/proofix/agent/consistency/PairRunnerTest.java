package com.proofix.agent.consistency;

import com.proofix.agent.consistency.Checker.Bucket;
import com.proofix.agent.consistency.PairRunner.Result;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.proof.TempRepo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A small Flask app with one planted fault of every kind, checked from the command's entry to its text. */
class PairRunnerTest {

    private static final boolean WINDOWS = File.separatorChar == '\\';
    private static final String PYTHON = WINDOWS ? "python" : "python3";
    private static final String APP = """
            import sqlite3, time
            from flask import Flask, request, redirect, session
            app = Flask(__name__)
            app.secret_key = "canary-key"
            hits = {"n": 0}
            def db(wait=5, level=None):
                return sqlite3.connect("app.db", timeout=wait, isolation_level=level)
            def one(c, sql, *a): return c.execute(sql, a).fetchone()[0]
            @app.get("/")
            def home():
                c = db(); n = one(c, "select have from stock"); c.close()
                return str(n)
            @app.post("/careless")          # reads, thinks, writes: a sale is lost
            def careless():
                c = db(); n = one(c, "select have from stock"); time.sleep(0.03)
                c.execute("update stock set have = ?", (n - 1,)); c.close()
                return redirect("/")
            @app.post("/careful")           # the database subtracts
            def careful():
                c = db(); time.sleep(0.03); c.execute("update stock set have = have - 1 where have > 0"); c.close()
                return redirect("/")
            @app.post("/voucher")           # looks first, then uses it: used twice
            def voucher():
                c = db(); used = one(c, "select count(*) from used"); time.sleep(0.03)
                if used:
                    c.close(); return "already used"
                c.execute("insert into used(voucher_id) values (1)"); c.close()
                return redirect("/")
            @app.post("/locks")             # refuses what overlaps, with a 500
            def locks():
                c = db(0)
                try:
                    c.execute("begin immediate"); time.sleep(0.03)
                    c.execute("update stock set have = have - 1"); c.execute("commit")
                finally: c.close()
                return redirect("/")
            @app.post("/locks-politely")    # the same, answered as a page with status 200
            def polite():
                try: return locks()
                except sqlite3.OperationalError as e:
                    app.logger.error("sale failed: %s", e); return "Sorry, try again"
            @app.post("/limited")           # counts in its memory, which no reset brings back
            def limited():
                hits["n"] += 1
                if hits["n"] > 14: time.sleep(0.03); return "too many", 429
                return careful()
            @app.post("/fails")
            def fails(): return "no", 500
            @app.post("/nothing")
            def nothing(): return redirect("/")
            @app.route("/login", methods=["GET", "POST"])
            def login():
                if request.method == "POST" and request.form["password"] == "canary-Pw-" + request.form["user"]:
                    session["user"] = request.form["user"]; return redirect("/me")
                return '<form method="post" action="/login"><input name="user"><input type="password" name="password"><button>Log in</button></form>'
            @app.get("/me")
            def me(): return session["user"] if "user" in session else redirect("/login")
            @app.post("/buy-as-member")
            def member():
                if "user" not in session: return redirect("/login")
                if request.form.get("token") != "t-" + session["user"]: return "no token", 400
                return careless()
            @app.get("/buy-as-member")
            def member_page():
                if "user" not in session: return redirect("/login")
                return '<form method="post"><input type="hidden" name="token" value="t-%s"></form>' % session["user"]
            """;
    private static final String RULES = """
            rules:
              - {name: stock, kind: never_negative, table: stock, value: have}
              - {name: voucher, kind: used_once, table: used, key: voucher_id}
            """;

    @TempDir
    Path dir;
    private TempRepo repo;
    private String said;

    @BeforeEach
    void app() throws Exception {
        boolean there = false;
        try {
            Process p = new ProcessBuilder(PYTHON, "-c", "import flask, sys; sys.exit(sys.version_info < (3, 11))").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Python here
        }
        assumeTrue(there, "Flask with Python 3.11 is not installed");
        repo = new TempRepo(dir.resolve("app"));
        repo.write("requirements.txt", "flask\n").write("app.py", APP).write(".gitignore", "*.db\n");
        assertEquals(0, new ProcessBuilder(PYTHON, "-c", "import sqlite3,sys; c=sqlite3.connect(sys.argv[1]); c.executescript('create table stock(have integer); "
                + "insert into stock values (10); create table used(voucher_id integer)')", repo.dir.resolve("app.db").toString()).start().waitFor());
        repo.commit("first");
    }

    private int check(String actions, int runs, String typed) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            return ConsistencyCommand.check(service, repo.dir, PYTHON + " -m flask --app app run", null, Actions.parse("shared: [all]\n" + actions), Rules.parse(RULES), runs,
                    new BufferedReader(new StringReader(typed)), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        } finally {
            said = bytes.toString(StandardCharsets.UTF_8);
        }
    }

    private static String action(String name) {
        return "  - {name: " + name + ", request: POST /" + name + ", touches: [all]}\n";
    }

    /** The part of the text about "name + name". */
    private String about(String name) {
        int at = said.indexOf(name + " + " + name + " (two customers): ");
        assertTrue(at >= 0, said);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\n(?! )").matcher(said);
        return said.substring(at, m.find(at) ? m.start() : said.length());
    }

    @Test
    void everyPlantedFaultLandsInItsOwnBucket() throws Exception {
        byte[] before = Files.readAllBytes(repo.dir.resolve("app.db"));
        int code = check("actions:\n" + action("careless") + action("careful") + action("voucher") + action("locks") + action("locks-politely") + action("fails") + action("nothing"), 6, "y\ny\n");
        assertEquals(ConsistencyCommand.NOT_CLEAN, code);
        assertTrue(said.contains("Check 28 pairs of actions, 6 overlapped runs each, in the copy? Fewer when the same problem keeps coming. At most about "), said);
        assertTrue(about("careless").contains("INCONSISTENT") && about("careless").contains("values of \"stock\" that neither order gives") && !about("careless").contains("broke \"stock\""), said);
        assertTrue(about("voucher").contains("INCONSISTENT") && about("voucher").contains("broke \"voucher\" in "), said);
        assertFalse(about("voucher").contains("neither order"), said);
        assertTrue(about("careful").contains(": clean. 6 of 6 runs overlapped."), said);
        for (String lock : List.of("locks", "locks-politely")) {
            assertTrue(about(lock).contains("NOT PROVEN SAFE") && about(lock).contains("the app refused the overlap: database is locked"), said);
            assertFalse(about(lock).contains("INCONSISTENT") || about(lock).contains("clean"), said);
        }
        assertTrue(about("fails").contains("NOT COVERED: \"fails\" fails even alone (status 500)"), said);
        assertTrue(about("nothing").contains("NOT COVERED: no rule sees anything change"), said);
        assertTrue(said.indexOf("INCONSISTENT") < said.indexOf("NOT PROVEN SAFE") && said.indexOf("NOT PROVEN SAFE") < said.indexOf(": clean"), said);
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(repo.dir.resolve("app.db"))), "the real database is not touched");
    }

    @Test
    void aLimitTheAppRemembersIsARefusalAndNotReliable() throws Exception {
        assertEquals(ConsistencyCommand.NOT_CLEAN, check("actions:\n" + action("limited"), 6, "y\ny\n"));
        assertTrue(about("limited").contains("NOT RELIABLE: after the runs the app answered differently"), said);
        assertTrue(said.contains("Changes every time, so not compared: none."), "another answer is no change by itself\n" + said);
        assertTrue(about("limited").contains("the app refused the overlap: request limit"), said);
        assertFalse(about("limited").contains("clean"), said);
    }

    @Test
    void twoAccountsKeepTheirLoginsAndTheirPasswordsStayHidden() throws Exception {
        String actions = "login: {page: /login, members: /me}\nactions:\n  - {name: member, request: POST /buy-as-member, from: /buy-as-member, touches: [all]}\n";
        assertEquals(ConsistencyCommand.NOT_CLEAN, check(actions, 6, "ann\ncanary-Pw-ann\nbob\ncanary-Pw-bob\ny\ny\n"));
        assertTrue(about("member").contains("INCONSISTENT"), said);
        assertFalse(said.contains("canary"), said);
        try (Stream<Path> all = Files.walk(dir.resolve("data"))) {
            for (Path f : all.filter(Files::isRegularFile).toList()) {
                assertFalse(new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1).contains("canary-Pw"), f.toString());
            }
        }
    }

    /** The whole way: a check is kept, the same code is refused, and the new commit is compared in a new copy. */
    @Test
    void theLastCheckIsDoneAgainOnANewCommit() throws Exception {
        String actions = "pairs: [{first: careless, second: careless, customers: 2}]\nactions:\n  - {name: careless, request: POST /careless}\n";
        Path a = Files.writeString(dir.resolve("a.yml"), actions);
        Path r = Files.writeString(dir.resolve("r.yml"), RULES);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            assertTrue(assertThrows(Rules.Unusable.class, () -> ConsistencyCommand.again(service, repo.dir, false, new BufferedReader(new StringReader("y\ny\n")), out)).getMessage().contains("no finished check"));
            Locked lock = Locked.read(a, r, null, PYTHON + " -m flask --app app run", 12);
            ConsistencyCommand.check(service, repo.dir, lock, false, new BufferedReader(new StringReader("")), out, q -> true, q -> true);
            assertTrue(assertThrows(Rules.Unusable.class, () -> ConsistencyCommand.again(service, repo.dir, false, new BufferedReader(new StringReader("y\ny\n")), out)).getMessage().contains("nothing was committed since"));
            repo.write("app.py", APP.replace("n = one(c, \"select have from stock\"); time.sleep(0.03)\n    c.execute(\"update stock set have = ?\", (n - 1,))", "time.sleep(0.03)\n    c.execute(\"update stock set have = have - 1\")"));
            repo.commit("a fix");
            bytes.reset();
            assertEquals(ConsistencyCommand.STOPPED, ConsistencyCommand.again(service, repo.dir, false, new BufferedReader(new StringReader("y\nn\n")), out));
            assertEquals(ConsistencyCommand.CLEAN, ConsistencyCommand.again(service, repo.dir, false, new BufferedReader(new StringReader("y\ny\n")), out), bytes.toString(StandardCharsets.UTF_8));
        }
        said = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(said.contains("Not found again in 12 tries: careless + careless (two customers)\n    Before: Problem: wrong data in "), said);
    }

    @Test
    void aNoChecksNothing() throws Exception {
        assertEquals(ConsistencyCommand.STOPPED, check("actions:\n" + action("careless"), 6, "y\nn\n"));
        assertTrue(said.contains("Nothing was checked."), said);
        assertFalse(said.contains("Rules checked"), said);
    }

    private static Result result(int overlapped, Map<Bucket, Integer> buckets, String notReliable) {
        return new Result("a", null, 60, 60, overlapped, buckets, Map.of(), Map.of(), Map.of(), Map.of(), List.of(), PairRunner.Answers.NONE, java.util.Set.of(), notReliable, null);
    }

    @Test
    void onlyConsistentRunsThatOverlappedAreClean() {
        assertFalse(result(0, Map.of(), null).clean());
        assertFalse(result(60, Map.of(Bucket.CONSISTENT, 59, Bucket.LOCKED, 1), null).clean());
        assertFalse(result(60, Map.of(Bucket.CONSISTENT, 60), "why").clean());
        assertTrue(result(50, Map.of(Bucket.CONSISTENT, 50), null).clean());
        String text = Report.text(List.of(result(0, Map.of(), null)), Map.of("r", 1), List.of(), java.util.Set.of(), List.of(), java.util.Set.of(), false, null, java.util.Set.of(), java.util.Set.of());
        assertTrue(text.contains("NOT TESTED: no run overlapped. 0 of 60 runs overlapped."), text);
    }

    @Test
    void theActionsFileIsChecked() throws Exception {
        assertEquals(3, Actions.parse("shared: [all]\nactions:\n" + action("a") + action("b")).pairs().size());
        for (String bad : List.of("actions: []", "actions:\n  - {name: a, request: POST http://example.com/}", "actions:\n  - {name: a, request: POST //example.com/}",
                "actions:\n  - {name: a, request: POST /a, needs: [b]}", "actions:\n  - {name: a, request: POST /a, needs: [b]}\n  - {name: b, request: POST /b, needs: [a]}",
                "actions:\n  - {name: a, request: POST /a, password: x}", "actions:\n  - {name: a, request: POST /a, only_prepares: true}")) {
            assertThrows(Rules.Unusable.class, () -> Actions.parse(bad), bad);
        }
        assertEquals(ConsistencyCommand.WRONG_USE, ConsistencyCommand.run(new String[] {"consistency", "check", "--quick"}, dir, System.in, System.out, new PrintStream(new ByteArrayOutputStream())));
    }
}
