package com.proofix.agent;

import com.proofix.agent.app.FakeApp;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code chat --prove <ref> --page <page>}: one proof, no key, no model; the Proof section and the exit codes. */
class ProveCommandTest {

    @TempDir
    Path tmp;

    FakeApp fake;
    TempRepo repo;
    Path graph;
    FakeClock clock;
    long afterP95 = 212;
    ByteArrayOutputStream bytes;
    final List<Thread> hooks = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        repo = new TempRepo(tmp.resolve("app"));
        repo.write("src/Service.txt", "slow\n").write(".gitignore", "target/\n");
        repo.commit("first");
        repo.branch("fix/faster", c -> c.write("src/Service.txt", "fast\n"));
        graph = TestMap.write(tmp.resolve("map.rl"));
        clock = new FakeClock();
        fake = new FakeApp();
        fake.answer = n -> "{\"id\":" + n + "}";
    }

    @AfterEach
    void tearDown() {
        if (fake.running()) fake.current().stop(Duration.ZERO);
    }

    int prove(String... more) {
        ScriptedExecutor[] ex = new ScriptedExecutor[1];
        ex[0] = new ScriptedExecutor(clock, users -> ex[0].calls() == 1 ? ScriptedExecutor.result(1000, 0, 0, 400, 957)
                : ScriptedExecutor.result(1000, 0, 0, 100, afterP95));
        bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(k -> null, new BufferedReader(new StringReader("")), ps, ps, clock,
                new AngioPaths(tmp.resolve("data")), name -> {
                    throw new AssertionError("--prove never builds a model");
                }, clock::advance, ex[0], Schedulers.computation(), fake.host(new HashMap<>(Map.of("PATH", "/bin")), hooks), null,
                repo.dir);
        List<String> args = new ArrayList<>(List.of("chat", "--prove", "fix/faster", "--page", "POST /checkout", "--graph",
                graph.toString(), "--base-url", fake.baseUrl(), "--target-p95-ms", "500", "--app-start", "run-app -PoolSize {pool_size}"));
        args.addAll(List.of(more));
        return ChatMain.run(args.toArray(String[]::new), env);
    }

    String output() {
        return bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void withoutTestsTheTargetMetIsImprovedExitSevenWithoutAKeyOrAModel() throws Exception {
        assertEquals(ChatMain.NOT_PROVEN, prove(), output());
        String o = output();
        assertTrue(o.contains("(map map.rl, no AI model)"), o);
        assertTrue(o.contains("Proving branch fix/faster against your current code ("), "the command is the consent: " + o);
        assertFalse(o.contains("[y/n]"), o);
        assertTrue(o.contains("Proof (DevBuddy) - branch fix/faster: IMPROVED\n"
                + "  Slowest 5% at 100 users: 957 -> 212 ms (-78%), within your 500 ms target. Tests not run, so not proven.\n"
                + "  Tests not run: no --test-cmd\n"), "no --test-cmd here, so not proven: " + o);
        assertEquals(2, fake.starts.size(), "only the two copies were started");
        assertFalse(fake.running(), "nothing is left running");
        assertEquals(List.of(), hooks);
        assertFalse(repo.git("worktree", "list").contains("worktrees"));
        assertTrue(Files.list(tmp.resolve("data").resolve("chats")).anyMatch(p -> p.toString().endsWith(".json")));
    }

    @Test
    void provenWithTestsIsZeroAndAnythingElseIsSeven() {
        String java = ProcessHandle.current().info().command().orElse("java");
        String tests = "\"" + java + "\" -cp \"" + Path.of("target", "test-classes").toAbsolutePath() + "\" "
                + ProofChatTest.Tests.class.getName();
        assertEquals(ChatMain.OK, prove("--test-cmd", tests), output());
        assertTrue(output().contains("Proof (DevBuddy) - branch fix/faster: PROVEN\n"), output());
        assertTrue(output().contains("  Your tests: 2 passed before, 2 passed after.\n"), output());
        afterP95 = 900;
        fake = newFake();
        assertEquals(ChatMain.NOT_PROVEN, prove("--test-cmd", tests), output());
        assertTrue(output().contains("Proof (DevBuddy) - branch fix/faster: NO REAL CHANGE\n"), output());
    }

    FakeApp newFake() {
        try {
            FakeApp f = new FakeApp();
            f.answer = n -> "{\"id\":" + n + "}";
            return f;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aRefusalIsSevenWithItsReason() throws Exception {
        repo.write("src/Service.txt", "edited\n");
        assertEquals(ChatMain.NOT_PROVEN, prove(), output());
        assertTrue(output().contains("Proof (DevBuddy) - fix/faster: NOT RUN\n  Your folder has uncommitted changes; commit or stash "
                + "them first, so 'before' is exactly what is running.\n"), output());
        assertEquals(0, fake.starts.size());
    }

    @Test
    void aBeforeThatDoesNotStartIsTheStartErrorCode() {
        fake.exitsAtStart = n -> true;
        assertEquals(ChatMain.APP_ERROR, prove(), output());
        assertTrue(output().contains(": NOT RUN\n  your current code did not start from its copy (the app exited while starting)"), output());
    }

    @Test
    void proveNeedsAppStartAndAPage() {
        bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(k -> null, new BufferedReader(new StringReader("")), ps, ps, clock,
                new AngioPaths(tmp.resolve("data")), name -> null, clock::advance, null);
        assertEquals(ChatMain.USAGE_ERROR, ChatMain.run(new String[] {"chat", "--prove", "fix/x", "--page", "POST /a", "--graph",
                "g.rl", "--base-url", "http://127.0.0.1:8080"}, env));
        assertTrue(output().contains("--prove needs --app-start"), output());
    }
}
