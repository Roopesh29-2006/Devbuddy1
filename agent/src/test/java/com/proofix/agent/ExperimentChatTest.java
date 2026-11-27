package com.proofix.agent;

import com.proofix.agent.app.FakeApp;
import com.proofix.agent.evidence.ReplyGuard;
import com.proofix.agent.report.ReportRenderer;
import com.proofix.runner.angio.AngioPaths;
import com.proofix.runner.graph.store.RunStore;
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
 * The whole chat of this task with the scripted model and a fake app: question -> fresh step-up (y) ->
 * findings -> run_experiment pool 50 (y) -> QUEUE_MOVED -> report with the code's Experiment section,
 * the work per request as the cause and no pool in the fix -> "should I increase the pool?" answered
 * from the experiment.
 */
class ExperimentChatTest {

    @TempDir
    Path tmp;

    private FakeApp fake;

    @AfterEach
    void tearDown() {
        if (fake != null && fake.running()) fake.current().stop(Duration.ZERO);
    }

    static final String PAGE = "POST /checkout";
    static final String BASE_50 = "20261126-201501-abcdef-users-050";
    static final String EXP_50 = "20261126-201502-abcdef-users-050";

    static Map<String, Object> ref(String run, String metric, String node, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("runId", run);
        m.put("metric", metric);
        if (node != null) m.put("node", node);
        if (value != null) m.put("value", value);
        return m;
    }

    static Map<String, Object> claim(String text, Object... refs) {
        return Map.of("text", text, "evidence", List.of(refs));
    }

    static Map<String, Object> report() {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", PAGE);
        a.put("problem", claim("At 50 users the average is 420 ms and the slowest 5% take 1137 ms.",
                ref(BASE_50, "avgMs", null, 420), ref(BASE_50, "callsPerRequest", TestMap.POSTGRES, 53)));
        Map<String, Object> rc = new HashMap<>(claim("Each request makes 53 database calls, one per record (N+1).",
                ref(BASE_50, "callsPerRequest", TestMap.POSTGRES, 53)));
        rc.put("status", "measured");
        a.put("rootCause", rc);
        a.put("evidence", List.of(claim("With a pool of 50 the wait fell from 333 ms to 0 ms per request, but database time rose "
                + "from 77 ms to 202 ms.", ref(BASE_50, "selfMsPerRequest", TestMap.POOL, 333), ref(EXP_50, "selfMsPerRequest",
                TestMap.POSTGRES, 202))));
        a.put("proposedFix", claim("Load the records in one query in CheckoutService.checkout instead of one per record.",
                Map.of("node", TestMap.SERVICE)));
        a.put("limits", List.of("one page only"));
        return a;
    }

    /** A level of the experiment on the map: the 25 Nov numbers with a pool of 50 (no wait, database 202 ms). */
    static RunStore.RunData experimentRun(String id, long users) {
        double avg = 213;
        return new RunStore.RunData(id, "stepup-level", TestMap.CHECKOUT, users, 30.0, "2026-11-26T20:16:00Z", 0.1, 329, 3290,
                avg, 260, 0, "2.33.1", 2.8, 0.007,
                List.of(new RunStore.Measured(TestMap.SERVICE, 1, 80.0, 1.2, 0.003, 329, false),
                        new RunStore.Measured(TestMap.REPO, 50, 70.0, 3.0, 0.007, 16450, false)),
                List.of(new RunStore.Observed(TestMap.POSTGRES, 53, 202, 202 / avg)),
                0.01, Map.of("INTERNAL", 0.01),
                List.of(new RunStore.Pooled(TestMap.POOL, 1, 0, 0, 0, 329)), 50L, "start-script override", 0L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theAgentTestsItsGuessAndTheReportFollowsTheExperiment() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        fake = new FakeApp();
        ScriptedExecutor executor = new ScriptedExecutor(clock, users -> ScriptedExecutor.result(1000L * users, 0, 0, 420, 1137));
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, executor.calls() == 1 ? TestMap.freshLevel(id, users) : experimentRun(id, users));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", PAGE, "levels", List.of(25, 50), "secondsPerLevel", 20))
                .call("run_hotspots", Map.of("runId", BASE_50))
                .call("run_experiment", Map.of("page", PAGE, "setting", "database connection pool size", "value", 50))
                .call("submit_report", report())
                .reply("The report is above.")
                .reply("No. The experiment showed the queue moved: with a pool of 50 the wait fell from 333 ms to 0 ms per "
                        + "request, but database time rose from 77 ms to 202 ms. The work per request is the cause.");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        List<Thread> hooks = new ArrayList<>();
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("Can checkout handle 50 users within 500 ms?\ny\ny\nShould I increase the pool?\n\n")),
                ps, ps, clock, paths, name -> model, clock::advance, executor, Schedulers.computation(),
                fake.host(Map.of("PATH", "/bin", "GOOGLE_API_KEY", ChatFlowTest.KEY), hooks));
        int code = ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url", fake.baseUrl(), "--target-p95-ms",
                "500", "--app-start", "run-app -PoolSize {pool_size}"}, env);
        String o = bytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(ChatMain.OK, code, o);
        assertEquals(0, model.left(), o);

        // DevBuddy owns the app: started with the map's pool (10), restarted with 50, restored to 10, stopped at the end
        assertEquals(List.of(List.of("run-app", "-PoolSize", "10"), List.of("run-app", "-PoolSize", "50"),
                List.of("run-app", "-PoolSize", "10")), fake.starts.stream().map(FakeApp.Start::words).toList());
        assertFalse(fake.running());
        assertTrue(o.contains("Run a step-up test on POST /checkout: 25, 50 users, 20 s each"), o);
        assertTrue(o.contains("Restart your app with database connection pool size = 50 (now 10), re-run the same test (25, 50 users, "
                + "20 s each, about 56 s), then restart it back to 10? [y/n] "), o);
        assertTrue(o.contains("Experiment: Testing 50 users... done"), o);
        assertTrue(o.contains("Restored database connection pool size = 10, app is ready."), o);

        // the report: the code's verdict and Experiment section, the work per request as the cause, no pool in the fix
        int report = o.indexOf("Target not met - POST /checkout");
        assertTrue(report > 0, o);
        String r = o.substring(report);
        assertTrue(r.contains("Does not meet the target (slowest 5% under 500 ms) at any level tested; at 25 users: 1137 ms."), r);
        assertTrue(r.contains("Root cause (measured)\n  Each request makes 53 database calls, one per record (N+1)."), r);
        assertTrue(r.contains(ReportRenderer.EXPERIMENT + "\n  database connection pool size = 50 (was 10): QUEUE_MOVED\n  "
                + "A bigger pool (50 instead of 10) improved the slowest 5% at 50 users from 499 to 260 ms, within your 500 ms target. Database time per request rose from 77 to 202 ms and the connection wait fell from 80% to 0% of the time, so the wait moved into the database. More connections do not remove the work per request.\n  Runs: baseline "
                + BASE_50 + ", experiment " + EXP_50 + "\n"), r);
        String fix = r.substring(r.indexOf("Proposed fix"), r.indexOf("Proof\n"));
        assertFalse(fix.toLowerCase().contains("pool"), fix);
        assertTrue(r.contains("Proof\n  Not yet tested - no before/after run of a fix.\n"), r);
        assertFalse(r.contains("Removed: a claim"), "every claim was backed: " + r);

        // the follow-up is answered from the experiment, every number backed, no untested-suggestion note
        assertTrue(o.contains("DevBuddy> No. The experiment showed the queue moved: with a pool of 50 the wait fell from 333 ms to 0 ms "
                + "per request, but database time rose from 77 ms to 202 ms. The work per request is the cause.\n"), o);
        assertFalse(o.contains(ReplyGuard.WARNING_PREFIX), o);
        assertFalse(o.contains(ReplyGuard.UNTESTED_NOTE), o);
        assertTrue(o.endsWith("Stopped your app.\n"), o);

        // the saved chat: everything, but never the start command
        try (Stream<Path> s = Files.list(paths.root().resolve("chats"))) {
            String saved = Files.readString(s.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow());
            assertFalse(saved.contains("run-app"), "never the start command");
            assertTrue(saved.contains("\"tool\" : \"run_experiment\""), saved);
            assertTrue(saved.contains("QUEUE_MOVED"), saved);
        }
        for (var req : model.requests) assertTrue(req.tools().containsKey("run_experiment"));
    }
}
