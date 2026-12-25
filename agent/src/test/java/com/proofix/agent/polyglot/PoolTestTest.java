package com.proofix.agent.polyglot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Test a setting": where the pool size comes from, and what four runs say about another one. The real shops are checked by hand. */
class PoolTestTest {

    @TempDir
    Path dir;

    private static PoolSetting one(String code) {
        List<PoolSetting> all = PoolSetting.in(code, "app.py", v -> null);
        assertEquals(1, all.size(), code + " -> " + all);
        return all.get(0);
    }

    @Test
    void theVariableAndItsDefaultAreFound() {
        for (String code : List.of(
                "engine = create_engine(url, pool_size=int(os.environ.get(\"DB_POOL\", \"7\")), max_overflow=0)",
                "options = {\"pool_size\": int(os.getenv('DB_POOL', 7)), \"max_overflow\": 0}",
                "SIZE = int(os.environ.get(\"DB_POOL\", \"7\"))\ncreate_engine(url, max_overflow=0, pool_size=SIZE)",
                "\"OPTIONS\": {\"pool\": {\"min_size\": 1, \"max_size\": int(os.environ.get(\"DB_POOL\", \"7\"))}},",
                "\"pool\": {\n  \"max_size\": env.int(\"DB_POOL\", default=7),\n}",
                "app.config[\"SQLALCHEMY_POOL_SIZE\"] = config(\"DB_POOL\", default=7, cast=int)\nMAX_OVERFLOW = 0")) {
            PoolSetting s = one(code);
            assertEquals("DB_POOL", s.variable(), code);
            assertEquals(7, s.current(), code);
            assertFalse(s.mayOverflow(), code);
        }
        assertTrue(one("create_engine(url, pool_size=int(os.environ.get('P', '7')))").mayOverflow(), "SQLAlchemy adds up to 10 by itself");
        assertNull(one("create_engine(url, pool_size=int(os.environ['P']))").current(), "no default: not known");
    }

    @Test
    void aFixedNumberIsNamedAndOtherSizesAreLeftAlone() {
        PoolSetting fixed = one("x = 1\ncreate_engine(url, pool_size=20)");
        assertNull(fixed.variable());
        assertEquals(20, fixed.current());
        assertEquals(2, fixed.line());
        for (String code : List.of("cache = Cache(max_size=100)", "# pool_size=5", "if pool_size == 3: pass", "thread_pool_size = 4", "print(pool_size)")) {
            assertEquals(List.of(), PoolSetting.in(code, "app.py", v -> null), code);
        }
    }

    @Test
    void theCurrentValueComesFromTheEnvironmentThenFromDotEnv() throws Exception {
        Files.writeString(dir.resolve("app.py"), "create_engine(url, pool_size=int(os.environ.get('DB_POOL', '7')))");
        Files.createDirectories(dir.resolve("tests"));
        Files.writeString(dir.resolve("tests/x.py"), "create_engine(url, pool_size=99)");
        assertEquals(7, PoolSetting.find(dir, dir, Map.of()).get(0).current());
        Files.writeString(dir.resolve(".env"), "SECRET=canary\nexport DB_POOL=\"9\" # note\n");
        List<PoolSetting> all = PoolSetting.find(dir, dir, Map.of());
        assertEquals(1, all.size(), "the tests' own pools don't count: " + all);
        assertEquals(9, all.get(0).current());
        assertFalse(all.toString().contains("canary"));
        assertEquals(3, PoolSetting.find(dir, dir, Map.of("DB_POOL", "3")).get(0).current());
    }

    /** Found on a real shop: a refused test must not stop the app the person is using. */
    @Test
    void aRefusedTestLeavesThePersonsAppRunning() throws Exception {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Files.writeString(repo.resolve("requirements.txt"), "flask\n");
        Files.writeString(repo.resolve("app.py"), "from flask import Flask\napp = Flask(__name__)\n@app.get(\"/a\")\ndef a():\n    return {}\n"
                + "create_engine(url, pool_size=int(os.environ.get('DB_POOL', '7')))\n");
        Files.writeString(repo.resolve("Server.java"), """
                public class Server {
                    public static void main(String[] a) throws Exception {
                        var s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", Integer.parseInt(a[0])), 0);
                        s.createContext("/", x -> { x.sendResponseHeaders(200, -1); x.close(); });
                        s.start();
                    }
                }
                """);
        String url = "http://127.0.0.1:" + port;
        try (PolyglotRepoService service = new PolyglotRepoService(dir.resolve("ws"))) {
            assertTrue(service.startApp(PolyglotRepoService.StartAppRequest.custom(repo, "java Server.java " + port, url, "/"), x -> { }).ready());
            for (int value : new int[] {500, 7, 9}) { // too big, already so, and a no to the question
                Map<String, Object> r = new PoolTest(service, ask -> false, x -> { }, Map.of()).run(com.proofix.runner.polyglot.PolyglotAnalyzer.analyze(repo),
                        new PoolTest.Request("DB_POOL", value, "GET", "/a", List.of(2), 2, 500, "", url, "/"), () -> { throw new AssertionError("not yet"); });
                assertEquals(PoolTest.NOT_RUN, r.get("result"));
                assertTrue(com.proofix.agent.app.ReadyCheck.answers(url + "/"), value + ": " + r);
            }
        }
    }

    private static PoolTest.Run run(double p95, double errors, double wait, List<CallSites.Repeated> repeated) {
        return new PoolTest.Run(p95, p95, errors, wait, new CallSites(20, 52, repeated, true, wait, p95, true, 5, null));
    }

    private static Map<String, Object> decide(double[] old, double[] with, double errorsOld, double errorsWith, double waitOld, double waitWith) {
        List<CallSites.Repeated> repeated = List.of(new CallSites.Repeated(new CallSites.Site(new CallSites.Place("app.py", 3, "lines"), null, false), 50, 1));
        Map<String, Object> out = new LinkedHashMap<>();
        PoolTest.decide(out, new PoolSetting("DB_POOL", 2, "app.py", 1, false),
                new PoolTest.Request("DB_POOL", 10, "GET", "/a", List.of(20), 5, 500, "", "", "/"), 20,
                List.of(run(old[0], errorsOld, waitOld, repeated), run(old[1], errorsOld, waitOld, repeated)),
                List.of(run(with[0], errorsWith, waitWith, repeated), run(with[1], errorsWith, waitWith, repeated)));
        return out;
    }

    @Test
    void theAnswerNeedsBothRunsToAgree() {
        Map<String, Object> helped = decide(new double[] {1000, 1200}, new double[] {400, 500}, 0, 0, 800, 10);
        assertEquals(PoolTest.HELPED, helped.get("result"));
        assertTrue(helped.get("lines").toString().contains("no pool size changes that"), "a bigger pool doesn't cure the repeated query: " + helped);
        assertTrue(helped.get("lines").toString().contains("set DB_POOL=10"), helped.toString());

        Map<String, Object> noise = decide(new double[] {1000, 600}, new double[] {500, 480}, 0, 0, 1, 1);
        assertEquals(PoolTest.NO_CHANGE, noise.get("result"));
        assertTrue(noise.get("lines").toString().contains("differ too much"), noise.toString());
        assertTrue(noise.get("lines").toString().contains("isn't what limits this page"), noise.toString());

        Map<String, Object> moved = decide(new double[] {1000, 1000}, new double[] {980, 990}, 0, 0, 800, 5);
        assertEquals(PoolTest.NO_CHANGE, moved.get("result"));
        assertTrue(moved.get("lines").toString().contains("the pool isn't the real limit"), moved.toString());

        assertTrue(decide(new double[] {1000, 1000}, new double[] {980, 990}, 0, 0, 800, 790).get("lines").toString().contains("still wait"));

        assertEquals(PoolTest.WORSE, decide(new double[] {400, 420}, new double[] {900, 800}, 0, 0, 1, 1).get("result"));
        assertEquals(PoolTest.WORSE, decide(new double[] {400, 420}, new double[] {100, 100}, 0, 0.2, 1, 1).get("result"), "fast errors are no help");
        assertEquals(PoolTest.HELPED, decide(new double[] {100, 100}, new double[] {400, 420}, 0.3, 0, 1, 1).get("result"));
    }
}
