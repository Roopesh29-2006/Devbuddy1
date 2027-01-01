package com.proofix.agent.consistency;

import com.proofix.agent.polyglot.IsolatedCopy;
import com.proofix.agent.polyglot.PolyglotRepoService;
import com.proofix.agent.proof.TempRepo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A small Flask app on a private PostgreSQL server, with one planted fault of every kind, from the command's entry to its text. */
class PostgresPairsTest {

    private static final String PYTHON = File.separatorChar == '\\' ? "python" : "python3";
    private static final String APP = """
            import os, threading, time
            from contextlib import closing
            import psycopg2
            from flask import Flask, request, redirect
            app = Flask(__name__)
            meeting = threading.Barrier(2)
            def meet():                     # both have looked before either writes, however busy the computer is
                try: meeting.wait(0.5)
                except threading.BrokenBarrierError: meeting.reset()
            def db(): return closing(psycopg2.connect(os.environ["SHOP_DB"]))
            def one(k, sql):
                k.execute(sql); return k.fetchone()[0]
            @app.get("/")
            def home():
                with db() as c, c.cursor() as k: return str(one(k, "select have from stock where id = 1"))
            @app.post("/careless")          # reads, thinks, writes, all in one transaction: a sale is lost
            def careless():
                with db() as c, c, c.cursor() as k:
                    n = one(k, "select have from stock where id = 1"); meet()
                    k.execute("update stock set have = %s where id = 1", (n - 1,))
                return redirect("/")
            @app.post("/careful")           # the second waits for the first
            def careful():
                with db() as c, c, c.cursor() as k:
                    n = one(k, "select have from stock where id = 1 for update"); time.sleep(0.03)
                    k.execute("update stock set have = %s where id = 1", (n - 1,))
                return redirect("/")
            @app.post("/voucher")           # looks first, then uses it: used twice
            def voucher():
                with db() as c, c, c.cursor() as k:
                    if one(k, "select count(*) from used"): return "already used"
                    meet(); k.execute("insert into used (voucher, open) values ('ONE', true)")
                return redirect("/")
            @app.post("/deadlock")          # two rows, in the other order for the second person
            def deadlock():
                first = int(request.form["who"])
                with db() as c, c, c.cursor() as k:
                    for i in (first, 3 - first):
                        k.execute("update stock set have = have - 1 where id = %s", (i,)); time.sleep(0.05)
                return redirect("/")
            @app.post("/strict")            # the database refuses one of them; the app answers with a page and status 200
            def strict():
                try:
                    with db() as c:
                        c.set_isolation_level(psycopg2.extensions.ISOLATION_LEVEL_SERIALIZABLE)
                        with c, c.cursor() as k:
                            n = one(k, "select have from stock where id = 1"); meet()
                            k.execute("update stock set have = %s where id = 1", (n - 1,))
                except psycopg2.OperationalError as e:
                    app.logger.error("sale failed: %s", e); return "Sorry, try again"
                return redirect("/")
            @app.post("/first")             # both make the same first row: one gets a server error
            def first():
                with db() as c, c, c.cursor() as k:
                    if not one(k, "select count(*) from seen"):
                        meet(); k.execute("insert into seen values (1, 0)")
                    k.execute("update seen set times = times + 1")
                return redirect("/")
            """;
    private static final String FILL = """
            import os, psycopg2
            with psycopg2.connect(os.environ["SHOP_DB"]) as c, c.cursor() as k:
                k.execute("create table stock (id serial primary key, have int); insert into stock (have) values (10), (10);"
                          "create table used (voucher text, open boolean); create table seen (id int primary key, times int)")
            """;
    private static final String RULES = """
            rules:
              - {name: stock, kind: never_negative, table: stock, value: have}
              - {name: voucher, kind: used_once, table: used, key: voucher, where: {open: true, voucher: ONE}}
              - {name: seen, kind: never_negative, table: seen, value: times}
            """;

    @TempDir
    Path dir;

    private static String about(String said, String name) {
        int at = said.indexOf(name + " + " + name + " (two customers): ");
        assertTrue(at >= 0, said);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\n(?! )").matcher(said);
        return said.substring(at, m.find(at) ? m.start() : said.length());
    }

    private static void flaskAndPostgres() {
        boolean there = false;
        try {
            Process p = new ProcessBuilder(PYTHON, "-c", "import flask, psycopg2, sys; sys.exit(sys.version_info < (3, 11))").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            there = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            // no Python here
        }
        assumeTrue(there, "Flask with Python 3.11 and psycopg2 are not installed");
    }

    /** Two groups, because every action is also paired with every other one of its group. */
    @ParameterizedTest
    @ValueSource(strings = {"careless careful deadlock", "voucher strict first"})
    void everyPlantedFaultLandsInItsOwnBucket(String group) throws Exception {
        flaskAndPostgres();
        TempRepo repo = new TempRepo(dir.resolve("app"));
        repo.write("requirements.txt", "flask\n").write("app.py", APP).write("fill.py", FILL).commit("first");
        List<String> names = List.of(group.split(" "));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PostgresSetup setup = PostgresSetup.parse("env: {SHOP_DB: \"{url}\"}\ncommands: [" + PYTHON + " fill.py]\n");
        StringBuilder actions = new StringBuilder("shared: [all]\nactions:\n");
        for (String n : names) actions.append("  - {name: ").append(n).append(", request: POST /").append(n).append(n.equals("deadlock") ? ", form: {who: \"{person}\"}" : "").append(", touches: [all]}\n");
        int code;
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            code = ConsistencyCommand.check(service, repo.dir, PYTHON + " -m flask --app app run", setup, Actions.parse(actions.toString()), Rules.parse(RULES), 5,
                    new BufferedReader(new StringReader("y\ny\n")), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        } catch (IsolatedCopy.Refused e) {
            assumeTrue(!e.getMessage().contains("is not installed here"), e.getMessage());
            throw e;
        }
        String said = bytes.toString(StandardCharsets.UTF_8);
        assertEquals(ConsistencyCommand.NOT_CLEAN, code);
        for (String n : names) {
            String it = about(said, n);
            switch (n) {
                case "careless" -> assertTrue(it.contains("INCONSISTENT") && it.contains("values of \"stock\" that neither order gives"), said);
                case "voucher" -> assertTrue(it.contains("INCONSISTENT") && it.contains("broke \"voucher\" in "), said);
                case "careful" -> assertTrue(it.contains(": clean. 5 of 5 runs overlapped."), said);
                case "first" -> assertTrue(it.contains(": SERVER ERROR in ") && it.contains("an answer that neither order gives in ") && it.contains("(status 500: "), said);
                default -> {
                    assertTrue(it.contains("NOT PROVEN SAFE") && it.contains("the app refused the overlap: deadlock, lock timeout or \"could not serialize\""), said);
                    assertFalse(it.contains("INCONSISTENT") || it.contains("clean"), said);
                }
            }
        }
        assertTrue(said.contains("Checked on a private PostgreSQL server") && !said.contains("SQLite lets"), said);
        assertEquals("", repo.git("status", "--porcelain"));
    }

    private static String again(PolyglotRepoService service, TempRepo repo) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ConsistencyCommand.again(service, repo.dir, false, new BufferedReader(new StringReader("y\ny\n")), new PrintStream(bytes, true, StandardCharsets.UTF_8));
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** Every check has a server of its own, filled by the same commands. */
    @Test
    void theLastCheckIsDoneAgainOnANewServer() throws Exception {
        flaskAndPostgres();
        TempRepo repo = new TempRepo(dir.resolve("app"));
        repo.write("requirements.txt", "flask\n").write("app.py", APP).write("fill.py", FILL).commit("first");
        Path actions = Files.writeString(dir.resolve("a.yml"), "pairs: [{first: careless, second: careless, customers: 2}, {first: voucher, second: voucher, customers: 2}]\n"
                + "actions:\n  - {name: careless, request: POST /careless}\n  - {name: voucher, request: POST /voucher}\n");
        Path rules = Files.writeString(dir.resolve("r.yml"), RULES);
        Path postgres = Files.writeString(dir.resolve("p.yml"), "env: {SHOP_DB: \"{url}\"}\ncommands: [" + PYTHON + " fill.py]\n");
        String sale = "careless + careless (two customers)\n    Before: Problem: wrong data in ";
        String voucher = "voucher + voucher (two customers)\n    Before: Problem: wrong data in ";
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("data"))) {
            Locked lock = Locked.read(actions, rules, postgres, PYTHON + " -m flask --app app run", 12);
            ConsistencyCommand.check(service, repo.dir, lock, false, new BufferedReader(new StringReader("")), new PrintStream(new ByteArrayOutputStream()), q -> true, q -> true);

            repo.write("app.py", APP + "# nothing is better\n").commit("fixes nothing");
            String said = again(service, repo);
            assertTrue(said.contains("Still there: " + sale) && said.contains("Still there: " + voucher), said);
            assertTrue(said.contains("Checked on a private PostgreSQL server"), said);

            String fixed = APP.replace("n = one(k, \"select have from stock where id = 1\"); meet()\n        k.execute(\"update stock set have = %s where id = 1\", (n - 1,))\n    return redirect(\"/\")\n@app.post(\"/careful\")",
                    "time.sleep(0.03)\n        k.execute(\"update stock set have = have - 1 where id = 1\")\n    return redirect(\"/\")\n@app.post(\"/careful\")");
            assertFalse(fixed.equals(APP));
            repo.write("app.py", fixed).commit("one real fix");
            said = again(service, repo);
            assertTrue(said.contains("Not found again in 12 tries: " + sale), said);
            assertTrue(said.contains("Still there: " + voucher), "the other one was not touched\n" + said);
        } catch (IsolatedCopy.Refused e) {
            assumeTrue(!e.getMessage().contains("is not installed here"), e.getMessage());
            throw e;
        }
        assertEquals("", repo.git("status", "--porcelain"));
    }

    @Test
    void theFileIsChecked() throws Exception {
        assertEquals("{url}", PostgresSetup.parse("env: {DATABASE_URL: \"{url}\"}\ncommands: [python manage.py migrate]\n").env().get("DATABASE_URL"));
        for (String bad : List.of("env: {A: \"{url}\"}", "env: {A: x}\ncommands: [python x.py]", "env: {A: \"{url}\"}\ncommands: []", "env: {PATH: \"{url}\"}\ncommands: [python x.py]",
                "env: {A: \"{url}\"}\ncommands: [python x.py]\npassword: x")) {
            assertThrows(Rules.Unusable.class, () -> PostgresSetup.parse(bad), bad);
        }
    }
}
