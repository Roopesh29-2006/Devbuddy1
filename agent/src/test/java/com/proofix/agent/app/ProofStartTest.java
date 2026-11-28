package com.proofix.agent.app;

import com.proofix.agent.FakeClock;
import com.proofix.agent.settings.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A proof's copy starts in its own folder, with the setting placeholders left out (its own config). */
class ProofStartTest {

    @TempDir
    Path tmp;

    private FakeApp fake;

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    @Test
    void aPlaceholderGoesWithItsOptionWord() throws Exception {
        Set<String> pool = Set.of("pool_size");
        assertEquals(List.of("powershell", "-File", "start.ps1", "-Db", "postgres"), CommandWords.leaveOut(
                List.of("powershell", "-File", "start.ps1", "-PoolSize", "{pool_size}", "-Db", "postgres"), pool));
        assertEquals(List.of("java", "-jar", "app.jar"), CommandWords.leaveOut(
                List.of("java", "-jar", "app.jar", "--spring.datasource.hikari.maximum-pool-size={pool_size}"), pool));
        assertEquals(List.of("java", "-jar", "app.jar"), CommandWords.leaveOut(
                List.of("java", "-Dpool={pool_size}", "-jar", "app.jar"), pool));
        List<String> none = List.of("run", "{pool_size}");
        assertEquals(none, CommandWords.leaveOut(none, Set.of()), "nothing to leave out: unchanged");
    }

    @Test
    void aPositionalPlaceholderCannotBeLeftOut() {
        for (List<String> words : List.of(List.of("run", "{pool_size}"), List.of("{pool_size}"), List.of("run", "size={pool_size}"))) {
            CommandWords.CommandException e = assertThrows(CommandWords.CommandException.class,
                    () -> CommandWords.leaveOut(words, Set.of("pool_size")), String.valueOf(words));
            assertTrue(e.getMessage().startsWith("DevBuddy cannot leave {pool_size} out of your --app-start command"), e.getMessage());
        }
    }

    @Test
    void aProgramInTheCopyIsFoundThere() throws Exception {
        Files.writeString(tmp.resolve("mvnw.cmd"), "@echo off\n");
        assertEquals(List.of(tmp.resolve("mvnw.cmd").toAbsolutePath().normalize().toString(), "-q", "test"),
                CommandWords.resolveIn(List.of("mvnw.cmd", "-q", "test"), tmp));
        assertEquals(List.of("powershell", "-File", "x.ps1"), CommandWords.resolveIn(List.of("powershell", "-File", "x.ps1"), tmp),
                "a program on the PATH stays");
        String abs = tmp.resolve("elsewhere.cmd").toAbsolutePath().toString();
        assertEquals(List.of(abs), CommandWords.resolveIn(List.of(abs), tmp));
    }

    @Test
    void theCopyStartsInItsFolderWithItsOwnConfig() throws Exception {
        fake = new FakeApp();
        FakeClock clock = new FakeClock();
        AppController app = new AppController(new AppController.Config(List.of("run", "-PoolSize", "{pool_size}", "-Db", "h2"),
                fake.baseUrl() + "/", null, Duration.ofSeconds(30), tmp.resolve("app.log")), Map.of("PATH", "/bin"), fake, clock,
                clock::advance, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        Settings.Pool pool = new Settings.Pool(10, false, Settings.How.PLACEHOLDER);
        Path copy = Files.createDirectories(tmp.resolve("copy"));
        assertTrue(app.start(pool.ownConfig(copy)).ready());
        assertEquals(List.of("run", "-Db", "h2"), fake.last().words());
        assertEquals(copy, fake.last().dir());
        assertTrue(app.start(pool.normal()).ready(), "a normal start is unchanged");
        assertEquals(List.of("run", "-PoolSize", "10", "-Db", "h2"), fake.last().words());
        assertEquals(null, fake.last().dir());
        assertTrue(app.start(pool.with(50)).ready(), "an experiment is unchanged");
        assertEquals(List.of("run", "-PoolSize", "50", "-Db", "h2"), fake.last().words());
        app.stop();
    }

    @Test
    void withTheEnvironmentWayTheCopyGetsNoPoolVariable() {
        Settings.Pool env = new Settings.Pool(10, false, Settings.How.ENV);
        AppController.Start s = env.ownConfig(tmp);
        assertEquals(Map.of(), s.env());
        assertEquals(Set.of(), s.leaveOut());
        assertEquals(tmp, s.dir());
    }
}
