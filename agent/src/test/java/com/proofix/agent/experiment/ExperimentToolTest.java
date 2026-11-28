package com.proofix.agent.experiment;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** run_experiment with a fake app and the scripted step-up: checks, approval, restart, the same test, restore. */
class ExperimentToolTest {

    @TempDir
    Path tmp;

    static final String PAGE = "POST /checkout";
    static final String POOL = Settings.POOL;

    private Path graph;
    private FakeClock clock;
    private FakeApp fake;
    private AppController app;
    private ScriptedExecutor executor;
    private Budget budget;
    private StepUps stepUps;
    private final Deque<Boolean> answers = new ArrayDeque<>();
    private final List<String> asked = new ArrayList<>();
    private ByteArrayOutputStream out;
    private StepUpTool stepUp;
    private Experiments experiments;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.write(tmp.resolve("map.rl"));
        clock = new FakeClock();
        fake = new FakeApp();
        out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        app = new AppController(new AppController.Config(List.of("run-app", "-PoolSize", "{pool_size}"), fake.baseUrl() + "/",
                null, Duration.ofSeconds(60), tmp.resolve("apps").resolve("a.log")), Map.of("PATH", "/bin"), fake, clock,
                clock::advance, ps);
        executor = ScriptedExecutor.healthy(clock);
        executor.onLevel = (users, id) -> { // the first step-up is the baseline (wait 333 ms), the next ones the experiment
            try {
                TestMap.addRun(graph, executor.calls() == 1 ? TestMap.freshLevel(id, users)
                        : ComparisonTest.experimentRun(id, users, 213, 0, 202));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        budget = new Budget(clock);
        stepUps = new StepUps();
        experiments = new Experiments();
        Approver approver = a -> {
            asked.add(a.question());
            return answers.isEmpty() || answers.removeFirst();
        };
        stepUp = new StepUpTool(graph, fake.baseUrl(), null, budget, approver, executor, ps);
    }

    @AfterEach
    void tearDown() {
        app.stop();
    }

    private ExperimentTool tool(Settings.Pool pool) {
        Approver approver = a -> {
            asked.add(a.question());
            return answers.isEmpty() || answers.removeFirst();
        };
        return new ExperimentTool(graph, stepUps, budget, approver, stepUp, app, pool,
                experiments, new com.proofix.agent.verdict.Target(), new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    static final Settings.Pool PLACEHOLDER = new Settings.Pool(10, false, Settings.How.PLACEHOLDER);

    private void startAppAndBaseline() {
        assertTrue(app.start(PLACEHOLDER.normal()).ready());
        Map<String, Object> r = stepUp.invoke(Map.of("page", PAGE, "levels", List.of(25, 50), "secondsPerLevel", 20));
        assertEquals(true, r.get("ran"), r.toString());
        stepUps.add(r);
        asked.clear();
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private Map<String, Object> run(ExperimentTool t, Object setting, Object value) {
        return t.invoke(Map.of("page", PAGE, "setting", setting, "value", value));
    }

    @Test
    void aYesRestartsWithTheValueRunsTheSameTestRestoresAndClassifies() {
        startAppAndBaseline();
        Map<String, Object> r = run(tool(PLACEHOLDER), POOL, 50);
        assertEquals(List.of("Restart your app with database connection pool size = 50 (now 10), re-run the same test (25, 50 users, "
                + "20 s each, about 56 s), then restart it back to 10? [y/n] "), asked);
        assertEquals(true, r.get("ran"), r.toString());
        assertEquals("QUEUE_MOVED", r.get("classification"));
        assertEquals("A bigger pool (50 instead of 10) improved the slowest 5% at 50 users from 499 to 256 ms, within your 1000 ms target. Database time per request rose from 77 to 202 ms and the connection wait fell from 80% to 0% of the time, so the wait moved into the database. More connections do not remove the work per request.", r.get("summary"));
        assertEquals(true, r.get("restored"));
        assertEquals(50, r.get("comparedAtUsers"));
        assertEquals(List.of("20261126-201501-abcdef-users-025", "20261126-201501-abcdef-users-050"), r.get("baselineRunIds"));
        assertEquals(List.of("20261126-201502-abcdef-users-025", "20261126-201502-abcdef-users-050"), r.get("experimentRunIds"));
        assertEquals(List.of(List.of("run-app", "-PoolSize", "10"), List.of("run-app", "-PoolSize", "50"), List.of("run-app", "-PoolSize", "10")),
                fake.starts.stream().map(FakeApp.Start::words).toList(), "started, restarted with 50, restored to 10");
        assertTrue(fake.running(), "the app is running again after the experiment");
        assertEquals(2, budget.testsUsed(), "the baseline and the experiment: one test each");
        assertEquals(2, executor.runs.get(1).request().levels().size());
        assertEquals(executor.runs.get(0).request().levels(), executor.runs.get(1).request().levels(), "the same levels");
        assertEquals(executor.runs.get(0).request().perLevel(), executor.runs.get(1).request().perLevel(), "the same seconds");
        String o = output();
        assertTrue(o.contains("Experiment: restarting your app with database connection pool size = 50...\n"
                + "Experiment: your app is ready with database connection pool size = 50 (0 s); checking its answers...\n"), o);
        assertTrue(o.contains("Experiment: Warming up POST /checkout"), o);
        assertTrue(o.contains("Experiment: Testing 50 users... done"), o);
        assertTrue(o.contains("Restored database connection pool size = 10, app is ready.\n"
                + "Experiment: restarts took 0 s (not counted toward the testing minutes).\n"), o);
        experiments.add(r); // as the chat's observer does with every run_experiment result
        assertEquals(1, experiments.all().size());
        assertTrue(experiments.isPair(java.util.Set.of("20261126-201501-abcdef", "20261126-201502-abcdef")));
    }

    @Test
    void aNoDoesNothing() {
        startAppAndBaseline();
        answers.add(false);
        Map<String, Object> r = run(tool(PLACEHOLDER), POOL, 50);
        assertEquals(false, r.get("ran"));
        assertEquals(false, r.get("approved"));
        assertEquals(1, fake.starts.size(), "no restart");
        assertEquals(1, budget.testsUsed(), "no budget used");
        assertEquals(1, executor.calls());
    }

    @Test
    void aSettingDevBuddyCannotMeasureIsRefusedWithItsReason() {
        startAppAndBaseline();
        Map<String, Object> threads = run(tool(PLACEHOLDER), "request thread count", 400);
        assertEquals(false, threads.get("ran"));
        assertEquals("DevBuddy does not measure the server's request queue yet.", threads.get("refused"));
        assertEquals("timeouts change errors, not speed; DevBuddy cannot compare them yet.",
                run(tool(PLACEHOLDER), "request timeouts", 30).get("refused"));
        assertEquals(List.of(), asked, "nobody was asked");
        assertTrue(run(tool(PLACEHOLDER), "heap size", 1).get("error").toString().startsWith("setting must be one of: "));
    }

    @Test
    void anOutOfRangeValueIsRefused() {
        startAppAndBaseline();
        assertEquals("the database connection pool size must be 1 to 50 (at most 5 times the current 10, and at most 100)",
                run(tool(PLACEHOLDER), POOL, 51).get("refused"));
        assertEquals(List.of(), asked);
    }

    @Test
    void withoutAFreshStepUpThereIsNoBaseline() {
        assertTrue(app.start(PLACEHOLDER.normal()).ready());
        assertEquals("run a fresh step-up of POST /checkout first (run_stepup): the experiment repeats it with the same levels "
                + "and seconds per level", run(tool(PLACEHOLDER), POOL, 50).get("refused"));
    }

    @Test
    void withoutAppStartOrAWayToSetThePoolItIsRefused() {
        startAppAndBaseline();
        ExperimentTool noApp = new ExperimentTool(graph, stepUps, budget, a -> true, stepUp, null, null, experiments,
                new com.proofix.agent.verdict.Target(), new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(ExperimentTool.NO_APP, run(noApp, POOL, 50).get("refused"));
        assertEquals(Settings.UNKNOWN_HOW, run(tool(new Settings.Pool(10, false, Settings.How.UNKNOWN)), POOL, 50).get("refused"));
    }

    @Test
    void theEnvironmentVariableIsSetForTheExperimentsStartOnly() {
        app = new AppController(new AppController.Config(List.of("run-app"), fake.baseUrl() + "/", null, Duration.ofSeconds(60),
                tmp.resolve("apps").resolve("b.log")), Map.of("PATH", "/bin"), fake, clock, clock::advance,
                new PrintStream(out, true, StandardCharsets.UTF_8));
        Settings.Pool env = new Settings.Pool(10, false, Settings.How.ENV);
        assertTrue(app.start(env.normal()).ready());
        stepUps.add(stepUp.invoke(Map.of("page", PAGE, "levels", List.of(50), "secondsPerLevel", 20)));
        Map<String, Object> r = run(tool(env), POOL, 40);
        assertEquals(true, r.get("ran"), r.toString());
        assertFalse(fake.starts.get(0).env().containsKey("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"));
        assertEquals("40", fake.starts.get(1).env().get("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"));
        assertFalse(fake.starts.get(2).env().containsKey("SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"), "restored to its own config");
    }

    @Test
    void anAppThatDoesNotStartWithTheValueIsRestoredAndReportedAsAResult() {
        startAppAndBaseline();
        fake.exitsAtStart = n -> n == 2;
        Map<String, Object> r = run(tool(PLACEHOLDER), POOL, 50);
        assertEquals(false, r.get("ran"));
        assertEquals("the app did not start with database connection pool size = 50", r.get("result"));
        assertEquals("the app exited while starting", r.get("why"));
        assertEquals(true, r.get("restored"));
        assertEquals(3, fake.starts.size());
        assertTrue(fake.running());
        assertEquals(1, budget.testsUsed(), "no test ran");
        assertTrue(output().contains("Restored database connection pool size = 10, app is ready."), output());
    }

    @Test
    void anExceptionDuringTheExperimentStillRestoresTheApp() {
        startAppAndBaseline();
        executor.onLevel = (users, id) -> {
            throw new IllegalStateException("the load generator broke");
        };
        Map<String, Object> r = run(tool(PLACEHOLDER), POOL, 50);
        assertTrue(r.containsKey("error"), r.toString());
        assertEquals(3, fake.starts.size(), "restored in the finally block");
        assertEquals(List.of("run-app", "-PoolSize", "10"), fake.last().words());
        assertTrue(fake.running());
        assertTrue(output().contains("Restored database connection pool size = 10, app is ready."), output());
        app.shutdown();
        assertFalse(output().contains("for the experiment"), "the experiment mark was cleared: " + output());
    }

    @Test
    void aFailedRestoreSaysLoudlyHowToRestartAndStopsFurtherExperiments() {
        startAppAndBaseline();
        fake.exitsAtStart = n -> n == 3; // the restore
        ExperimentTool t = tool(PLACEHOLDER);
        Map<String, Object> r = run(t, POOL, 50);
        assertEquals(true, r.get("ran"), "the experiment itself ran: " + r);
        assertEquals(false, r.get("restored"));
        assertTrue(output().contains("!!! DevBuddy could not restart your app with database connection pool size = 10 (the app exited "
                + "while starting). Start it yourself the way you normally do, then continue the chat.\n"), output());
        assertEquals("the app could not be restarted after the last experiment; no more experiments in this chat",
                run(t, POOL, 50).get("refused"));
    }

    @Test
    void changedAnswersWithTheValueMakeItInconclusiveWithTheReason() {
        fake.answer = n -> "{\"orderId\":" + n + ",\"total\":5}";
        fake.status = n -> n == 2 ? 404 : 200; // with the experiment's value the page answers 404
        startAppAndBaseline();
        Map<String, Object> r = run(tool(PLACEHOLDER), POOL, 50);
        assertEquals(true, r.get("ran"), r.toString());
        assertEquals("INCONCLUSIVE", r.get("classification"));
        assertEquals(false, r.get("answersSame"));
        assertEquals("Inconclusive: POST /checkout answers changed (status 2xx -> 4xx; missing fields: orderId, total) with "
                + "database connection pool size = 50, so the two tests are not comparable.", r.get("summary"));
        assertEquals(null, r.get("findings"), "no finding from times of different answers");
        experiments.add(r); // as the chat's observer does
        assertEquals(Comparison.Kind.INCONCLUSIVE, experiments.all().get(0).kind());
        assertEquals(null, experiments.all().get(0).finding());
        assertTrue(fake.running(), "restored as always");
    }

    @Test
    void sameAnswersLeaveTheClassificationAlone() {
        fake.answer = n -> "{\"orderId\":" + n + ",\"total\":5}";
        startAppAndBaseline();
        Map<String, Object> r = run(tool(PLACEHOLDER), POOL, 50);
        assertEquals(true, r.get("answersSame"));
        assertEquals("QUEUE_MOVED", r.get("classification"));
        assertEquals("2xx", ((Map<?, ?>) r.get("answersWith")).get("status"));
    }
}
