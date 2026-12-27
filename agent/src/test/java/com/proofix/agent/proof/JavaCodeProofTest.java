package com.proofix.agent.proof;

import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedExecutor;
import com.proofix.agent.TestMap;
import com.proofix.agent.app.AppController;
import com.proofix.agent.app.AppProcess;
import com.proofix.agent.app.RealAppLauncher;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** prove_fix with a real Java program whose classes may come from another folder than the copy. The times are real, the number of requests is small. */
class JavaCodeProofTest {

    private static final String JAR = "This copy is running classes from another folder, so DevBuddy can't compare. ";
    private static final String PART = "This copy uses a part of your project that it didn't build itself (prices.jar), so DevBuddy can't compare. ";
    private static final String APP = """
            package acme;
            import com.sun.net.httpserver.HttpServer;
            import java.net.InetSocketAddress;
            public class App {
                public static void main(String[] a) throws Exception {
                    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(a[0])), 0);
                    s.createContext("/", x -> {
                        byte[] b = ("{\\"total\\":" + acme.prices.Prices.total() + "}").getBytes();
                        x.sendResponseHeaders(200, b.length);
                        x.getResponseBody().write(b);
                        x.close();
                    });
                    s.start();
                }
            }
            """;
    private static final String PRICES = "package acme.prices;\npublic class Prices { public static int total() { try { Thread.sleep(%d); } catch (InterruptedException e) { } return %d; } }\n";

    @TempDir
    Path dir;
    private TempRepo repo;
    private int port;
    private String said;

    @BeforeEach
    void repo() throws Exception {
        repo = new TempRepo(dir.resolve("app"));
        repo.write("app/src/main/java/acme/App.java", APP).write("prices/src/main/java/acme/prices/Prices.java", PRICES.formatted(80, 10)).write(".gitignore", "target/\n");
        repo.commit("first");
        repo.branch("fix/faster", c -> c.write("prices/src/main/java/acme/prices/Prices.java", PRICES.formatted(5, 10)));
        repo.branch("fix/wrong", c -> c.write("prices/src/main/java/acme/prices/Prices.java", PRICES.formatted(5, 99)));
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
    }

    private static void run(Path in, String... words) throws IOException {
        Path log = Files.createTempFile("build", ".log");
        try {
            Process p = new ProcessBuilder(words).directory(in.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (p.waitFor() != 0) throw new IOException(Files.readString(log));
        } catch (InterruptedException e) {
            throw new IOException(e);
        } finally {
            Files.deleteIfExists(log);
        }
    }

    /** Compiles both parts in {@code at} and packs them as target/app.jar and target/prices.jar. */
    private static void build(Path at) throws IOException {
        run(at, "javac", "-d", "prices/target/classes", "prices/src/main/java/acme/prices/Prices.java");
        run(at, "javac", "-d", "app/target/classes", "-cp", "prices/target/classes", "app/src/main/java/acme/App.java");
        Files.createDirectories(at.resolve("target"));
        run(at, "jar", "cf", "target/prices.jar", "-C", "prices/target/classes", ".");
        run(at, "jar", "cf", "target/app.jar", "-C", "app/target/classes", ".");
    }

    /** The real launcher, with one second to stop instead of twenty: this app has nothing to clean up. */
    private static AppProcess start(List<String> words, Map<String, String> env, Path log, Path dir) throws IOException {
        AppProcess app = new RealAppLauncher().start(words, env, log, dir);
        return new AppProcess() {
            @Override
            public boolean isAlive() {
                return app.isAlive();
            }

            @Override
            public boolean stop(Duration grace) {
                return app.stop(Duration.ofSeconds(1));
            }

            @Override
            public long pid() {
                return app.pid();
            }
        };
    }

    private List<String> start(Object app, Object prices, String... more) {
        List<String> w = new java.util.ArrayList<>(List.of("java"));
        w.addAll(List.of(more));
        w.addAll(List.of("-cp", app + File.pathSeparator + prices, "acme.App", String.valueOf(port)));
        return w;
    }

    private Map<String, Object> prove(String ref, AppController.CopyWords words) throws Exception {
        String url = "http://127.0.0.1:" + port;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        AppController app = new AppController(new AppController.Config(List.of("java"), url + "/", null, Duration.ofSeconds(60), dir.resolve("app.log")),
                System.getenv(), JavaCodeProofTest::start, Clock.systemUTC(), d -> Thread.sleep(d.toMillis()), ps).from(repo.dir, words);
        FakeClock clock = new FakeClock();
        ScriptedExecutor real = new ScriptedExecutor(clock, users -> {
            long slowest = 0;
            try {
                for (int i = 0; i < 8; i++) {
                    long t = System.nanoTime();
                    URI.create(url + "/checkout").toURL().openStream().readAllBytes();
                    if (i > 2) slowest = Math.max(slowest, (System.nanoTime() - t) / 1_000_000);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return ScriptedExecutor.result(1000, 0, 0, slowest, slowest);
        });
        Budget budget = new Budget(clock);
        StepUpTool stepUp = new StepUpTool(TestMap.write(dir.resolve("map.rl")), url, "{}".getBytes(), budget, a -> true, real, ps);
        ProveTool tool = new ProveTool(new StepUps(), budget, a -> true, stepUp, app, new Settings.Pool(10, false, Settings.How.UNKNOWN),
                new Target(500, Target.Source.OPTION), ps, new ProveTool.Setup(repo.dir, dir.resolve("data"), "20261226-101500-abcd", new TreeMap<>(System.getenv()),
                new TestCommand(List.of("java", "-version"), Duration.ofSeconds(60), new TreeMap<>(System.getenv()), clock), clock, url, "{}".getBytes(), h -> { }, h -> { }, false, true));
        try {
            return tool.invoke(Map.of("page", "POST /checkout", "ref", ref));
        } finally {
            app.stop();
            said = out.toString(StandardCharsets.UTF_8);
        }
    }

    private void stopped(String why, Map<String, Object> r) {
        assertEquals("NOT RUN", r.get("result"), r.toString());
        assertTrue(r.get("why").toString().startsWith(why), r.get("why").toString());
        assertFalse(r.toString().contains(dir.toString()), "no folder name leaves the computer");
        assertEquals(null, r.get("lines"));
    }

    @Test
    void aJarInAnotherFolderGetsNoVerdict() throws Exception {
        Path old = dir.resolve("old build");
        run(dir, "git", "clone", "-q", repo.dir.toString(), old.toString());
        build(old);
        stopped(JAR, prove("fix/wrong", copy -> start(old.resolve("target/app.jar"), old.resolve("target/prices.jar"))));
        assertTrue(said.contains("acme.App in ") && said.contains("old build"), "the terminal says which class and which folder: " + said);
        assertFalse(said.contains("Proof: before: "), "no load on the wrong code");
    }

    @Test
    void aModuleOfTheLocalMavenStoreGetsNoVerdict() throws Exception {
        Path old = dir.resolve("old");
        run(dir, "git", "clone", "-q", repo.dir.toString(), old.toString());
        build(old);
        Path store = Files.createDirectories(dir.resolve(".m2/repository/acme/prices/1.0")).resolve("prices.jar");
        Files.copy(old.resolve("target/prices.jar"), store);
        stopped(PART, prove("fix/faster", copy -> {
            build(copy);
            return start("target/app.jar", store);
        }));
    }

    /** The first copy is fine, the second isn't: still no verdict, and the fix isn't called broken. */
    @Test
    void theSecondCopyIsCheckedToo() throws Exception {
        Path old = dir.resolve("old");
        run(dir, "git", "clone", "-q", repo.dir.toString(), old.toString());
        build(old);
        stopped(JAR, prove("fix/faster", copy -> {
            build(copy);
            return copy.toString().endsWith("-before") ? start("target/app.jar", "target/prices.jar") : start(old.resolve("target/app.jar"), "target/prices.jar");
        }));
    }

    @Test
    void anAppThatCantBeAskedGetsNoVerdict() throws Exception {
        stopped("DevBuddy couldn't check where this copy's classes come from, so it can't compare. ", prove("fix/faster", copy -> {
            build(copy);
            return start("target/app.jar", "target/prices.jar", "-XX:+DisableAttachMechanism");
        }));
    }

    @Test
    void aNormalAppIsJudgedAsBefore() throws Exception {
        AppController.CopyWords own = copy -> {
            build(copy);
            return start("target/app.jar", "target/prices.jar");
        };
        Map<String, Object> good = prove("fix/faster", own);
        assertEquals("PROVEN", good.get("result"), good + "\n" + said);
        Map<String, Object> wrong = prove("fix/wrong", own);
        assertEquals("BROKE SOMETHING", wrong.get("result"), wrong + "\n" + said);
    }
}
