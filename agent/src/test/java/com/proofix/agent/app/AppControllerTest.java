package com.proofix.agent.app;

import com.proofix.agent.FakeClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DevBuddy owning the app: start, ready, stop, placeholders, environment, Ctrl+C (with a fake app). */
class AppControllerTest {

    @TempDir
    Path tmp;

    private FakeApp fake;
    private FakeClock clock;
    private ByteArrayOutputStream out;

    static final Map<String, String> ENV = Map.of("PATH", "/bin", "JAVA_HOME", "/jdk", "GOOGLE_API_KEY", "k1",
            "GEMINI_API_KEY", "k2", "MY_SECRET", "s", "GITHUB_TOKEN", "t", "DB_PASSWORD", "p", "aws_access_key_id", "a",
            "SPRING_PROFILES_ACTIVE", "dev");

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakeApp();
        clock = new FakeClock();
        out = new ByteArrayOutputStream();
    }

    @AfterEach
    void tearDown() {
        if (fake.running()) fake.current().stop(Duration.ZERO);
    }

    private AppController controller(List<String> words, String readyLog, int timeoutS) {
        return new AppController(new AppController.Config(words, fake.baseUrl() + "/", readyLog, Duration.ofSeconds(timeoutS),
                tmp.resolve("apps").resolve("chat-app.log")), ENV, fake, clock, clock::advance,
                new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    private AppController healthController(int timeoutS) {
        return new AppController(new AppController.Config(List.of("run-app"), fake.baseUrl() + "/actuator/health", null,
                Duration.ofSeconds(timeoutS), tmp.resolve("apps").resolve("chat-app.log"), true), ENV, fake, clock, clock::advance,
                new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    @Test
    void aHealthUrlMustAnswer2xxNotJustAnswer() {
        fake.seedsLate = n -> true; // first answers are 404: up, but not healthy
        AppController app = healthController(120);
        AppController.Started s = app.start(AppController.Start.PLAIN);
        assertTrue(s.ready(), String.valueOf(s.why()));
        assertTrue(s.took().toMillis() >= 2 * com.proofix.agent.Thresholds.APP_READY_POLL.toMillis(), "waited past the 404s");
        app.stop();
    }

    @Test
    void aHealthUrlAnswering503IsNeverReady() {
        fake.status = n -> 503;
        AppController.Started s = healthController(5).start(AppController.Start.PLAIN);
        assertFalse(s.ready());
        assertTrue(s.why().contains("not ready"), s.why());
    }

    @Test
    void startsUntilReadyThenStops() {
        AppController app = controller(List.of("run-app"), "demo data:", 120);
        AppController.Started s = app.start(AppController.Start.PLAIN);
        assertTrue(s.ready(), String.valueOf(s.why()));
        assertTrue(app.running());
        assertTrue(ReadyCheck.portBusy(fake.baseUrl()), "the app answers on its port");
        assertTrue(app.stop());
        assertFalse(fake.running());
        assertFalse(ReadyCheck.portBusy(fake.baseUrl()));
    }

    @Test
    void theAppNeverSeesKeysSecretsTokensOrPasswords() {
        AppController app = controller(List.of("run-app"), null, 120);
        app.start(new AppController.Start(Map.of(), Map.of("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE", "50")));
        assertEquals(new TreeSet<>(Set.of("PATH", "JAVA_HOME", "SPRING_PROFILES_ACTIVE", "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE")),
                fake.last().envNames());
        assertEquals("50", fake.last().env().get("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"));
        app.stop();
    }

    @Test
    void placeholdersAreFilledForEachStart() {
        AppController app = controller(List.of("start.ps1", "-PoolSize", "{pool_size}", "--x={pool_size}m"), null, 120);
        assertEquals(List.of("pool_size"), app.placeholders());
        assertTrue(app.start(new AppController.Start(Map.of("pool_size", "10"), Map.of())).ready());
        assertEquals(List.of("start.ps1", "-PoolSize", "10", "--x=10m"), fake.last().words());
        assertTrue(app.start(new AppController.Start(Map.of("pool_size", "50"), Map.of())).ready());
        assertEquals(List.of("start.ps1", "-PoolSize", "50", "--x=50m"), fake.last().words());
        assertEquals(1, fake.stops, "the first start was stopped before the second");
        AppController.Started missing = app.start(AppController.Start.PLAIN);
        assertFalse(missing.ready());
        assertEquals("the --app-start command has {pool_size}, which DevBuddy does not fill", missing.why());
        app.stop();
    }

    @Test
    void notReadyInTimeIsStoppedAndSaysWhy() {
        fake.neverPrintsReady = n -> true;
        AppController app = controller(List.of("run-app"), "demo data:", 5);
        AppController.Started s = app.start(AppController.Start.PLAIN);
        assertFalse(s.ready());
        assertEquals("the app was not ready after 5 s", s.why());
        assertTrue(s.took().compareTo(Duration.ofSeconds(5)) >= 0, "polled until the timeout on the clock: " + s.took());
        assertFalse(fake.running(), "stopped");
    }

    @Test
    void anAppThatExitsOrCannotBeRunIsAResult() {
        fake.exitsAtStart = n -> n == 1;
        fake.launchFails = n -> n == 2;
        AppController app = controller(List.of("run-app"), null, 120);
        assertEquals("the app exited while starting", app.start(AppController.Start.PLAIN).why());
        assertEquals("the --app-start command could not be run (IOException)", app.start(AppController.Start.PLAIN).why());
    }

    @Test
    void shutdownStopsTheAppOnceAndNamesARunningExperiment() {
        AppController app = controller(List.of("run-app"), null, 120);
        app.start(AppController.Start.PLAIN);
        app.experiment("database connection pool size = 50");
        app.shutdown();
        app.shutdown();
        assertFalse(fake.running());
        assertEquals("Stopped your app; it was running with database connection pool size = 50 for the experiment. "
                + "Nothing was changed on disk.\n", out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
        assertFalse(app.start(AppController.Start.PLAIN).ready(), "nothing starts after the chat ended");
    }

    @Test
    void theCommandIsSplitLikeASimpleShellCommand() throws Exception {
        assertEquals(List.of("powershell", "-ExecutionPolicy", "Bypass", "-File", "tools\\angio\\start-demo.ps1", "-Graph",
                        "C:\\work\\my map.rl", "-PoolSize", "{pool_size}"),
                CommandWords.split("powershell -ExecutionPolicy Bypass -File tools\\angio\\start-demo.ps1 -Graph \"C:\\work\\my map.rl\""
                        + "  -PoolSize {pool_size}"));
        assertEquals(List.of("a", ""), CommandWords.split("a \"\""));
        assertThrows(CommandWords.CommandException.class, () -> CommandWords.split("a \"b"));
        assertThrows(CommandWords.CommandException.class, () -> CommandWords.split("   "));
    }

    @Test
    void hiddenVariableNames() {
        for (String n : List.of("GOOGLE_API_KEY", "GEMINI_API_KEY", "MY_KEY", "keystore", "CLIENT_SECRET", "GH_TOKEN", "PGPASSWORD")) {
            assertTrue(AppEnv.hidden(n), n);
        }
        for (String n : List.of("PATH", "JAVA_HOME", "SPRING_DATASOURCE_URL", "TEMP")) assertFalse(AppEnv.hidden(n), n);
    }

    @Test
    void aLaterStartIsNotReadyOnAnEarlierStartsReadyLine() {
        AppController app = controller(List.of("run-app"), "demo data:", 30);
        assertTrue(app.start(AppController.Start.PLAIN).ready(), "the first start prints the ready line");
        fake.neverPrintsReady = n -> n == 2; // answers HTTP at once, but is still getting ready (seeding)
        AppController.Started s = app.start(AppController.Start.PLAIN);
        assertFalse(s.ready(), "the first start's line in the shared log must not count");
        assertEquals("the app was not ready after 30 s", s.why());
        fake.neverPrintsReady = n -> false;
        assertTrue(app.start(AppController.Start.PLAIN).ready(), "a third start that prints its own line is ready");
        app.stop();
    }

    @Test
    void theReadyTextCountsOnlyFromWhereThisStartBegan() throws Exception {
        Path log = tmp.resolve("shared.log");
        java.nio.file.Files.writeString(log, "first start\ndemo data: ready\n");
        long from = ReadyCheck.size(log);
        assertTrue(ReadyCheck.logHas(log, "demo data:", 0));
        assertFalse(ReadyCheck.logHas(log, "demo data:", from));
        java.nio.file.Files.writeString(log, "second start\n", java.nio.file.StandardOpenOption.APPEND);
        assertFalse(ReadyCheck.logHas(log, "demo data:", from));
        java.nio.file.Files.writeString(log, "demo data: ready\n", java.nio.file.StandardOpenOption.APPEND);
        assertTrue(ReadyCheck.logHas(log, "demo data:", from));
        assertEquals(0, ReadyCheck.size(tmp.resolve("missing.log")));
    }
}
