package com.proofix.agent;

import com.proofix.agent.app.FakeApp;
import com.proofix.agent.evidence.ReplyGuard;
import com.proofix.agent.proof.ProofVerdict;
import com.proofix.agent.proof.TempRepo;
import com.proofix.runner.angio.AngioPaths;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.junit.jupiter.api.AfterEach;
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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole chat of this task with the scripted model, a temp git repo and a fake app: question -> step-up (y)
 * -> report ("Not yet tested") -> "test my fix on branch fix/faster" -> prove_fix (y) -> PROVEN -> the report's
 * Proof section, written by our code (the model's own proof text is ignored).
 */
class ProofChatTest {

    @TempDir
    Path tmp;

    private FakeApp fake;

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    static final String PAGE = "POST /checkout";
    static final String STEP_50 = "20261126-201501-abcdef-users-050";
    static final String BEFORE_50 = "20261126-201502-abcdef-users-050";
    static final String AFTER_50 = "20261126-201503-abcdef-users-050";

    static Map<String, Object> report(boolean withModelProof) {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", PAGE);
        a.put("problem", ExperimentChatTest.claim("At 50 users the average is 420 ms.",
                ExperimentChatTest.ref(STEP_50, "avgMs", null, 420)));
        Map<String, Object> rc = new HashMap<>(ExperimentChatTest.claim("Each request makes 53 database calls, one per record (N+1).",
                ExperimentChatTest.ref(STEP_50, "callsPerRequest", TestMap.POSTGRES, 53)));
        rc.put("status", "measured");
        a.put("rootCause", rc);
        a.put("evidence", List.of(ExperimentChatTest.claim("The database is called 53 times per request.",
                ExperimentChatTest.ref(STEP_50, "callsPerRequest", TestMap.POSTGRES, 53))));
        a.put("proposedFix", ExperimentChatTest.claim("Load the records in one query in CheckoutService.checkout.",
                Map.of("node", TestMap.SERVICE)));
        if (withModelProof) {
            a.put("proof", List.of(ExperimentChatTest.claim("The proposed fix is proven and works perfectly.",
                    ExperimentChatTest.ref(AFTER_50, "p95Ms", null, 212))));
        }
        a.put("limits", List.of("one page only"));
        return a;
    }

    /** The person's tests: two passing tests in a surefire report. */
    public static final class Tests {
        public static void main(String[] args) throws Exception {
            Path f = Path.of("target", "surefire-reports", "TEST-app.AppTest.xml");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "<?xml version=\"1.0\"?><testsuite><testcase classname=\"app.AppTest\" name=\"a\"/>"
                    + "<testcase classname=\"app.AppTest\" name=\"b\"/></testsuite>");
        }
    }

    @Test
    void theFixIsProvenAndTheReportShowsDevBuddysProof() throws Exception {
        TempRepo repo = new TempRepo(tmp.resolve("app"));
        repo.write("src/Service.txt", "one call per record\n").write(".gitignore", "target/\n");
        String head = repo.commit("first");
        repo.branch("fix/faster", c -> c.write("src/Service.txt", "one query\n"));
        Map<String, String> files = repo.files();

        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        fake = new FakeApp();
        fake.answer = n -> "{\"orderId\":" + n + ",\"total\":42}";
        ScriptedExecutor[] ex = new ScriptedExecutor[1];
        ScriptedExecutor executor = new ScriptedExecutor(clock, users -> ex[0].calls() == 3
                ? ScriptedExecutor.result(1000, 0, 0, 100, 212) : ScriptedExecutor.result(1000, 0, 0, 420, 957));
        ex[0] = executor;
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, TestMap.freshLevel(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", PAGE, "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("submit_report", report(false))
                .reply("The report is above.")
                .call("prove_fix", Map.of("page", PAGE, "ref", "fix/faster"))
                .call("submit_report", report(true))
                .reply("DevBuddy's result: PROVEN. The slowest 5% at 50 users went from 957 to 212 ms.");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        List<Thread> hooks = new ArrayList<>();
        String java = ProcessHandle.current().info().command().orElse("java");
        String testCmd = "\"" + java + "\" -cp \"" + Path.of("target", "test-classes").toAbsolutePath() + "\" " + Tests.class.getName();
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("Can checkout handle 50 users within 500 ms?\ny\n"
                        + "test my fix on branch fix/faster\ny\n\n")),
                ps, ps, clock, paths, name -> model, clock::advance, executor, Schedulers.computation(),
                fake.host(new HashMap<>(System.getenv()), hooks), null, repo.dir);
        int code = ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(), "--target-p95-ms",
                "500", "--app-start", "run-app -PoolSize {pool_size}", "--test-cmd", testCmd}, env);
        String o = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(ChatMain.OK, code, o);
        assertEquals(0, model.left(), o);

        // the first report: no proof yet
        int first = o.indexOf("Target not met - POST /checkout");
        int second = o.indexOf("Target not met - POST /checkout", first + 1);
        assertTrue(first > 0 && second > first, o);
        assertTrue(o.substring(first, second).contains("Proof\n  Not yet tested - no before/after run of a fix.\n"), o);

        // the proof: asked once, run on the copies, the person's app back
        assertTrue(o.contains("Prove branch fix/faster against your current code (" + head.substring(0, 7) + ")? 1 file changed (+1 -1). "
                + "DevBuddy will: run your tests on both, restart your app on each, check POST /checkout answers, and run the same "
                + "test (25, 50 users, 20 s each) twice"), o);
        assertTrue(o.contains("Proof: your tests on after: 2 passed"), o);
        assertTrue(o.contains("Restarted your app from your folder; it is ready."), o);
        assertEquals(List.of(List.of("run-app", "-PoolSize", "10"), List.of("run-app"), List.of("run-app"),
                List.of("run-app", "-PoolSize", "10")), fake.starts.stream().map(FakeApp.Start::words).toList());

        // the second report: DevBuddy's Proof section, never the model's proof text
        String r = o.substring(second);
        assertTrue(r.contains(ProofVerdict.HEADING + " - branch fix/faster: PROVEN\n"
                + "  Slowest 5% at 50 users: 957 -> 212 ms (-78%), within your 500 ms target.\n"
                + "  Your tests: 2 passed before, 2 passed after.\n"
                + "  POST /checkout answers: same status, fields and values\n"
                + "  Database calls per request: 53 -> 53.\n"
                + "  Runs: before " + BEFORE_50 + ", after " + AFTER_50 + "\n"), r);
        assertFalse(r.contains("Not yet tested"), r);
        assertFalse(o.contains("works perfectly"), "the model's proof text is never shown");
        assertFalse(r.contains("the proposed fix is proven"), r);
        assertTrue(o.contains("DevBuddy> DevBuddy's result: PROVEN. The slowest 5% at 50 users went from 957 to 212 ms.\n"), o);
        assertFalse(o.contains(ReplyGuard.WARNING_PREFIX), o);

        // the person's folder, untouched; no copies left; nothing absolute saved
        assertEquals(head, repo.head());
        assertEquals("", repo.git("status", "--porcelain"));
        assertEquals(files, repo.files());
        assertFalse(repo.git("worktree", "list").contains("worktrees"), repo.git("worktree", "list"));
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            String saved = Files.readString(s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow());
            assertFalse(saved.contains("run-app"), "never the start command");
            assertFalse(saved.contains(Tests.class.getName()), "never the test command");
            assertFalse(saved.contains(tmp.toString()) || saved.contains(tmp.toString().replace('\\', '/')), "no absolute paths");
            assertTrue(saved.contains("\"tool\" : \"prove_fix\""), saved);
        }
        for (var req : model.requests) assertTrue(req.tools().containsKey("prove_fix"));
    }
}
