package com.proofix.agent.proof;

import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedExecutor;
import com.proofix.agent.TestMap;
import com.proofix.agent.app.AppController;
import com.proofix.agent.app.FakeApp;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * prove_fix end to end below the chat: a temp git repo with the fix on a branch, the person's "tests" (a
 * tiny Java program that writes a surefire report from the copy's tests.txt), the fake app and the
 * scripted step-up (slow before, fast after). No real app, no load, no model.
 */
class ProveToolTest {

    @TempDir
    Path tmp;

    static final String PAGE = "POST /checkout";
    static final Settings.Pool POOL = new Settings.Pool(10, false, Settings.How.PLACEHOLDER);

    /** The person's test command: one passing test per line of tests.txt ("name" or "name fail"), as a surefire report. */
    public static final class WritesReport {
        public static void main(String[] args) throws Exception {
            StringBuilder cases = new StringBuilder();
            for (String line : Files.readAllLines(Path.of("tests.txt"))) {
                if (line.isBlank()) continue;
                String[] w = line.strip().split(" ");
                cases.append("<testcase classname=\"app.AppTest\" name=\"").append(w[0]).append("\">")
                        .append(w.length > 1 ? "<failure message=\"x\"/>" : "").append("</testcase>");
            }
            Path f = Path.of("target", "surefire-reports", "TEST-app.AppTest.xml");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "<?xml version=\"1.0\"?><testsuite>" + cases + "</testsuite>");
        }
    }

    TempRepo repo;
    Path graph;
    FakeClock clock;
    FakeApp fake;
    AppController app;
    ScriptedExecutor executor;
    Budget budget;
    StepUps stepUps;
    StepUpTool stepUp;
    ByteArrayOutputStream out;
    PrintStream ps;
    final List<String> asked = new ArrayList<>();
    final Deque<Boolean> answers = new ArrayDeque<>();
    final List<Thread> hooks = new ArrayList<>();
    long beforeP95 = 957;
    long afterP95 = 212;
    long afterErrors = 0;
    Runnable duringSecondRun = () -> { };
    /** The executor's call number of the proof's "before" test (an earlier step-up of the chat moves it). */
    int firstProofCall = 1;

    @BeforeEach
    void setUp() throws Exception {
        repo = new TempRepo(tmp.resolve("app"));
        repo.write("tests.txt", "one\ntwo\nthree\n").write("src/Service.txt", "slow\n").write(".gitignore", "target/\n");
        repo.commit("first");
        repo.branch("fix/faster", c -> c.write("src/Service.txt", "fast\nfaster\n"));
        graph = TestMap.write(tmp.resolve("map.rl"));
        clock = new FakeClock();
        fake = new FakeApp();
        fake.answer = n -> "{\"orderId\":" + n + ",\"total\":42}"; // other ids, the same total: the same answer
        out = new ByteArrayOutputStream();
        ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        app = new AppController(new AppController.Config(List.of("run-app", "-PoolSize", "{pool_size}", "-Db", "h2"),
                fake.baseUrl() + "/", "demo data:", Duration.ofSeconds(60), tmp.resolve("data").resolve("apps").resolve("c-app.log")),
                Map.of("PATH", "/bin"), fake, clock, clock::advance, ps);
        executor = new ScriptedExecutor(clock, users -> {
            boolean before = (executor.calls() - firstProofCall) % 2 == 0;
            if (!before) duringSecondRun.run();
            return ScriptedExecutor.result(1000, before ? 0 : afterErrors, 0, (before ? beforeP95 : afterP95) / 2,
                    before ? beforeP95 : afterP95);
        });
        budget = new Budget(clock);
        stepUps = new StepUps();
        stepUp = new StepUpTool(graph, fake.baseUrl(), "{\"cartId\":1}".getBytes(), budget, a -> true, executor, ps);
        assertTrue(app.start(POOL.normal()).ready(), "the person's app runs, as in a chat");
    }

    @AfterEach
    void tearDown() {
        app.stop();
    }

    ProveTool tool(boolean withTests, boolean commandIsConsent, boolean restore) {
        TestCommand tests = withTests ? new TestCommand(List.of(ProcessHandle.current().info().command().orElse("java"), "-cp",
                Path.of("target", "test-classes").toAbsolutePath().toString(), WritesReport.class.getName()), Duration.ofSeconds(60),
                new TreeMap<>(System.getenv()), clock) : null;
        ProveTool.Setup setup = new ProveTool.Setup(repo.dir, tmp.resolve("data"), "20261128-101500-abcd",
                new TreeMap<>(System.getenv()), tests, clock, fake.baseUrl(), "{\"cartId\":1}".getBytes(), hooks::add, hooks::remove,
                restore, commandIsConsent);
        Approver approver = a -> {
            asked.add(a.question());
            return answers.isEmpty() || answers.removeFirst();
        };
        return new ProveTool(stepUps, budget, approver, stepUp, app, POOL, new Target(500, Target.Source.OPTION), ps, setup);
    }

    Map<String, Object> prove(ProveTool t, String ref) {
        return t.invoke(Map.of("page", PAGE, "ref", ref));
    }

    String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    Path worktrees() {
        return tmp.resolve("data").resolve("worktrees");
    }

    void assertCopiesGoneAndFolderUnchanged(String head, Map<String, String> files) throws Exception {
        assertFalse(Files.exists(worktrees().resolve("20261128-101500-abcd-before")));
        assertFalse(Files.exists(worktrees().resolve("20261128-101500-abcd-after")));
        assertFalse(repo.git("worktree", "list").contains("abcd"));
        assertEquals(head, repo.head());
        assertEquals("main", repo.git("branch", "--show-current").strip());
        assertEquals("", repo.git("status", "--porcelain"));
        assertEquals(files, repo.files());
    }

    @Test
    void aFasterBranchWithPassingTestsIsProven() throws Exception {
        String head = repo.head();
        Map<String, String> files = repo.files();
        Map<String, Object> r = prove(tool(true, false, true), "fix/faster");
        assertEquals(true, r.get("ran"), r.toString());
        assertEquals("PROVEN", r.get("result"), r.toString());
        assertEquals("Proof (DevBuddy) - branch fix/faster: PROVEN", r.get("summary"));
        assertEquals(List.of("Slowest 5% at 100 users: 957 -> 212 ms (-78%), within your 500 ms target.",
                "Your tests: 3 passed before, 3 passed after.", "POST /checkout answers: same status, fields and values",
                "Database calls per request: 53 -> 53.", "Runs: before 20261126-201501-abcdef-users-100, after 20261126-201502-abcdef-users-100"), r.get("lines"));
        assertEquals(1, asked.size());
        assertTrue(asked.get(0).startsWith("Prove branch fix/faster against your current code (" + head.substring(0, 7) + ")? "
                + "1 file changed (+2 -1). DevBuddy will: run your tests on both,"), asked.get(0));
        assertTrue(asked.get(0).contains("(10, 25, 50, 100 users, 20 s each) twice"), "the default levels without a step-up");
        assertEquals(2, budget.testsUsed());
        // starts: the person's app, before, after, the person's app again
        assertEquals(4, fake.starts.size());
        assertEquals(List.of("run-app", "-Db", "h2"), fake.starts.get(1).words(), "the copy runs with its own pool setting");
        assertEquals(worktrees().resolve("20261128-101500-abcd-before"), fake.starts.get(1).dir());
        assertEquals(worktrees().resolve("20261128-101500-abcd-after"), fake.starts.get(2).dir());
        assertEquals(List.of("run-app", "-PoolSize", "10", "-Db", "h2"), fake.starts.get(3).words());
        assertNull(fake.starts.get(3).dir(), "the person's own app starts from their folder again");
        assertTrue(fake.running());
        assertCopiesGoneAndFolderUnchanged(head, files);
        assertEquals(List.of(), hooks, "the Ctrl+C hook is removed afterwards");
        String o = output();
        for (String line : List.of("Proof: made two copies of your code (worktrees" + java.io.File.separator + "20261128-101500-abcd-before",
                "Proof: your tests on before: 3 passed", "Proof: before: Warming up POST /checkout", "Proof: after: Testing 100 users",
                "Restarted your app from your folder; it is ready.", "Proof: removed the two copies.", "(not counted toward the testing minutes)")) {
            assertTrue(o.contains(line), line + "\n" + o);
        }
        assertFalse(o.contains(tmp.toString()), "no absolute paths printed");
        assertTrue(Files.exists(tmp.resolve("data/apps/20261128-101500-abcd-tests-after.log")));
    }

    @Test
    void theChatsStepUpLevelsAreUsed() throws Exception {
        Map<String, Object> s = stepUp.invoke(Map.of("page", PAGE, "levels", List.of(25, 50), "secondsPerLevel", 30));
        stepUps.add(s);
        firstProofCall = 2;
        Map<String, Object> r = prove(tool(false, false, true), "fix/faster");
        assertTrue(asked.get(0).contains("(25, 50 users, 30 s each) twice"), asked.get(0));
        assertTrue(asked.get(0).contains("not run your tests (no --test-cmd)"), asked.get(0));
        assertEquals("IMPROVED", r.get("result"), "target met but tests not run");
        assertTrue(((List<?>) r.get("lines")).get(0).toString().endsWith("Tests not run, so not proven."));
    }

    @Test
    void aMissingTestAfterBrokeSomething() throws Exception {
        repo.git("branch", "-D", "fix/faster");
        repo.branch("fix/faster", c -> c.write("tests.txt", "one\nthree fail\n").write("src/Service.txt", "fast\n"));
        Map<String, Object> r = prove(tool(true, false, true), "fix/faster");
        assertEquals("BROKE SOMETHING", r.get("result"));
        assertEquals("What broke: 2 tests that passed before do not pass after: app.AppTest#three (fails), app.AppTest#two (missing).",
                ((List<?>) r.get("lines")).get(0));
    }

    @Test
    void changedAnswersBrokeSomething() {
        fake.answer = n -> n == 3 ? "{\"orderId\":1}" : "{\"orderId\":1,\"total\":5}";
        Map<String, Object> r = prove(tool(true, false, true), "fix/faster");
        assertEquals("BROKE SOMETHING", r.get("result"));
        assertEquals(false, r.get("answersSame"));
        assertTrue(r.get("broke").toString().contains("POST /checkout answers changed: missing fields: total"), r.toString());
        assertFalse(r.toString().contains("\"total\":5") || r.toString().contains("=5}"), "values are never kept");
    }

    @Test
    void aFasterBranchWithAnotherTotalBrokeSomething() {
        fake.answer = n -> "{\"orderId\":" + n + ",\"total\":" + (n == 3 ? 84 : 42) + "}";
        Map<String, Object> r = prove(tool(true, false, true), "fix/faster");
        assertEquals("BROKE SOMETHING", r.get("result"), r.toString());
        assertTrue(r.get("broke").toString().contains("POST /checkout answers changed: values changed: total"), r.toString());
        assertEquals(List.of("total"), ((Map<?, ?>) r.get("answersDiff")).get("valuesChanged"));
        assertFalse(r.toString().contains("\"total\":84") || r.toString().contains("=84}") || r.toString().contains("=84,"), "values are never kept");
    }

    @Test
    void theCopiesAreRemovedWhenAStepThrows() throws Exception {
        String head = repo.head();
        Map<String, String> files = repo.files();
        duringSecondRun = () -> {
            throw new IllegalStateException("the load test broke");
        };
        Map<String, Object> r = prove(tool(false, false, true), "fix/faster");
        assertTrue(r.containsKey("error"), r.toString());
        assertCopiesGoneAndFolderUnchanged(head, files);
        assertTrue(fake.running(), "the person's app was restarted");
        assertNull(fake.last().dir());
        assertEquals(List.of(), hooks);
    }

    @Test
    void ctrlCStopsTheAppAndRemovesTheCopies() {
        duringSecondRun = () -> {
            if (hooks.isEmpty()) return;
            hooks.get(0).run(); // what the JVM does on Ctrl+C
            assertFalse(Files.exists(worktrees().resolve("20261128-101500-abcd-before")));
            assertFalse(fake.running());
            hooks.clear();
        };
        prove(tool(false, false, true), "fix/faster");
        assertFalse(Files.exists(worktrees().resolve("20261128-101500-abcd-after")));
    }

    @Test
    void refusalsCostNothingAndCreateNothing() throws Exception {
        repo.write("src/Service.txt", "edited\n");
        assertEquals(Copies.DIRTY, prove(tool(true, false, true), "fix/faster").get("refused"));
        repo.git("checkout", "--", ".");
        assertEquals("DevBuddy cannot find the branch or commit \"fix/nothing\" in your repository.",
                prove(tool(true, false, true), "fix/nothing").get("refused"));
        assertTrue(prove(tool(true, false, true), "main").get("refused").toString().contains("is the same commit as your current code"));
        assertEquals(ProveTool.NO_APP, new ProveTool(stepUps, budget, a -> true, stepUp, null, null, new Target(), ps, null)
                .invoke(Map.of("page", PAGE, "ref", "fix/faster")).get("refused"));
        Budget almost = new Budget(clock, 4, Duration.ZERO);
        ProveTool.Setup setup = new ProveTool.Setup(repo.dir, tmp.resolve("data"), "x", Map.of(), null, clock, fake.baseUrl(), null,
                hooks::add, hooks::remove, true, false);
        assertEquals("this needs 2 load tests but only 1 of the 5 tests per chat is left",
                new ProveTool(stepUps, almost, a -> true, stepUp, app, POOL, new Target(), ps, setup)
                        .invoke(Map.of("page", PAGE, "ref", "fix/faster")).get("refused"));
        assertEquals(List.of(), asked, "nothing was asked");
        assertEquals(0, budget.testsUsed());
        assertEquals(1, fake.starts.size(), "the app was not touched");
        assertFalse(Files.exists(worktrees()) && Files.list(worktrees()).anyMatch(p -> !p.getFileName().toString().startsWith(".")));
    }

    @Test
    void aNoCostsNothing() {
        answers.add(false);
        Map<String, Object> r = prove(tool(true, false, true), "fix/faster");
        assertEquals(false, r.get("approved"));
        assertEquals(0, budget.testsUsed());
        assertEquals(1, fake.starts.size());
    }

    @Test
    void withTheCommandAsConsentNothingIsAskedAndTheAppIsNotRestarted() {
        Map<String, Object> r = prove(tool(true, true, false), "fix/faster");
        assertEquals("PROVEN", r.get("result"));
        assertEquals(List.of(), asked);
        assertTrue(output().contains("Proving branch fix/faster against your current code ("), output());
        assertEquals(3, fake.starts.size(), "the person's app, before, after; no restart");
        assertFalse(fake.running());
    }

    @Test
    void anAfterThatDoesNotStartBrokeSomething() {
        fake.exitsAtStart = n -> n == 3;
        Map<String, Object> r = prove(tool(false, false, true), "fix/faster");
        assertEquals("BROKE SOMETHING", r.get("result"));
        assertTrue(r.get("broke").toString().contains("the app did not start from branch fix/faster (the app exited while starting)"),
                r.toString());
        assertEquals(1, budget.testsUsed(), "only the before test ran");
        assertTrue(((List<?>) r.get("lines")).contains("Speed not compared: after did not start."), r.toString());
    }

    @Test
    void errorsAfterWhereBeforeHadNoneAreCounted() {
        afterErrors = 7;
        Map<String, Object> r = prove(tool(false, false, true), "fix/faster");
        assertEquals("BROKE SOMETHING", r.get("result"));
        assertTrue(r.get("broke").toString().contains("after had 7 errors (5xx 7) at 10 users, where before had none"), r.toString());
    }

    @Test
    void aCommitIdIsNamedAsACommit() throws Exception {
        String id = repo.git("rev-parse", "fix/faster").strip();
        Map<String, Object> r = prove(tool(true, false, true), id.substring(0, 9));
        assertEquals("commit " + id.substring(0, 7), r.get("what"));
    }

    @Test
    void copiesThatAnswerBeforeTheyAreReadyAreStillProven() {
        // the 28 Nov real run: each copy answers HTTP (404, empty) while it seeds, then prints its ready line;
        // the shared app log already holds the earlier start's ready line
        fake.seedsLate = n -> n == 3; // "after": the earlier start's ready line is already in the log
        Map<String, Object> r = prove(tool(true, false, true), "fix/faster");
        assertEquals("PROVEN", r.get("result"), r.toString());
        assertEquals(true, r.get("answersSame"), r.toString());
        assertEquals("2xx", ((Map<?, ?>) r.get("answersAfter")).get("status"), "no answer from the seeding window");
    }
}
