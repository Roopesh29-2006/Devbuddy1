package com.proofix.agent.tools;

import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedExecutor;
import com.proofix.agent.TestMap;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** run_stepup: caps, budget and approval in our code, progress lines, rate limits. No load is sent. */
class StepUpToolTest {

    @TempDir
    Path tmp;

    private Path graph;
    private final FakeClock clock = new FakeClock();
    private final ByteArrayOutputStream progress = new ByteArrayOutputStream();
    private final List<Approver.Ask> asked = new ArrayList<>();
    private Budget budget;
    private ScriptedExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.write(tmp.resolve("map.rl"));
        budget = new Budget(clock);
        executor = ScriptedExecutor.healthy(clock);
    }

    private StepUpTool tool(boolean... answers) {
        return tool("http://127.0.0.1:8080", answers);
    }

    private StepUpTool tool(String baseUrl, boolean... answers) {
        int[] i = {0};
        Approver approver = p -> {
            asked.add(p);
            return i[0] < answers.length && answers[i[0]++];
        };
        return new StepUpTool(graph, baseUrl, "{\"cartId\":1}".getBytes(), budget, approver, executor,
                new PrintStream(progress, true, StandardCharsets.UTF_8));
    }

    private static Map<String, Object> args(String page, List<Integer> levels, int seconds) {
        return Map.of("page", page, "levels", levels, "secondsPerLevel", seconds);
    }

    private String progress() {
        return progress.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void yesRunsTheTestAndReturnsPerLevelResults() {
        Map<String, Object> r = tool(true).invoke(args("POST /checkout", List.of(10, 25), 30));
        assertEquals(1, executor.calls());
        assertEquals(1, asked.size());
        assertEquals("Run a step-up test on POST /checkout: 10, 25 users, 30 s each (about 1 min 16 s)? [y/n] ",
                asked.get(0).question());
        assertEquals(true, r.get("ran"));
        List<?> levels = (List<?>) r.get("levels");
        assertEquals(2, levels.size());
        Map<?, ?> first = (Map<?, ?>) levels.get(0);
        assertEquals(10, first.get("users"));
        assertEquals(13.0, first.get("avgMs"));
        assertEquals(0L, first.get("errors"));
        assertEquals(0L, first.get("rateLimited"));
        assertEquals("20261126-201501-abcdef-users-010", first.get("runId"));
        assertNull(r.get("breakingPoint"));
        assertEquals(List.of("20261126-201501-abcdef-users-010", "20261126-201501-abcdef-users-025"), r.get("runIds"));
        assertEquals(Map.of("testsLeft", 4, "secondsLeft", 530L), r.get("budget"));
        assertEquals("Warming up POST /checkout with 10 users for 10 seconds (not counted)...\n"
                + "Testing 10 users... done: avg 13 ms, 0 errors\n"
                + "Testing 25 users... done: avg 14 ms, 0 errors\n", progress());
        assertArrayEquals("{\"cartId\":1}".getBytes(), executor.runs.get(0).request().body());
    }

    @Test
    void inThePageTheFinishedLinesAreTheConsolesLinesAndTheRunningLevelUpdatesInPlace() {
        Map<String, Object> console = tool(true).invoke(args("POST /checkout", List.of(10, 25), 30));
        List<String> consoleLines = List.of(progress().split("\n"));
        com.proofix.agent.ui.Events events = new com.proofix.agent.ui.Events();
        executor = ScriptedExecutor.healthy(clock);
        executor.liveSnapshots = true;
        budget = new Budget(clock);
        StepUpTool page = new StepUpTool(graph, "http://127.0.0.1:8080", "{\"cartId\":1}".getBytes(), budget, p -> true, executor,
                new com.proofix.agent.ui.UiLines(events, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
        page.events(events);
        assertEquals(console.get("levels"), page.invoke(args("POST /checkout", List.of(10, 25), 30)).get("levels"), "the same run");
        List<String> finished = new ArrayList<>();
        List<String> live = new ArrayList<>();
        for (Map<String, Object> e : events.of("line")) {
            (Boolean.TRUE.equals(e.get("live")) ? live : finished).add(e.get("key") + " " + e.get("text"));
        }
        assertEquals(List.of("stepup-warmup " + consoleLines.get(0), "stepup-10 " + consoleLines.get(1), "stepup-25 " + consoleLines.get(2)),
                finished, "byte for byte the console's lines, each with its key");
        assertEquals(List.of("stepup-warmup " + consoleLines.get(0), "stepup-10 Testing 10 users...", "stepup-10 Testing 10 users... 15 of 30 s",
                "stepup-25 Testing 25 users...", "stepup-25 Testing 25 users... 15 of 30 s"), live);
    }

    @Test
    void noDoesNotRunTheTestAndCostsNothing() {
        Map<String, Object> r = tool(false).invoke(args("POST /checkout", List.of(10, 25), 30));
        assertEquals(0, executor.calls());
        assertEquals(1, asked.size());
        assertEquals(false, r.get("ran"));
        assertEquals(false, r.get("approved"));
        assertTrue(((String) r.get("note")).contains("Continue without it"));
        assertEquals(Map.of("testsLeft", 5, "secondsLeft", 600L), r.get("budget"));
        assertEquals("", progress());
    }

    @Test
    void theSixthTestIsRefusedBeforeAsking() {
        StepUpTool t = tool(true, true, true, true, true, true);
        for (int i = 0; i < 5; i++) assertEquals(true, t.invoke(args("POST /checkout", List.of(10), 5)).get("ran"));
        Map<String, Object> sixth = t.invoke(args("POST /checkout", List.of(10), 5));
        assertEquals(false, sixth.get("ran"));
        assertEquals("the budget of 5 load tests per chat is used up", sixth.get("refused"));
        assertEquals(5, asked.size(), "not asked for the sixth");
        assertEquals(5, executor.calls());
    }

    @Test
    void aTestThatWouldPassTenMinutesIsRefusedBeforeAsking() {
        StepUpTool t = tool(true, true, true);
        // 2 levels x 120 s + 10 s warm-up = 250 s each on the fake clock; estimate 256 s
        assertEquals(true, t.invoke(args("POST /checkout", List.of(10, 25), 120)).get("ran"));
        assertEquals(true, t.invoke(args("POST /checkout", List.of(10, 25), 120)).get("ran"));
        assertEquals(Duration.ofSeconds(500), budget.timeUsed());
        Map<String, Object> third = t.invoke(args("POST /checkout", List.of(10, 25), 120));
        assertEquals(false, third.get("ran"));
        assertEquals("this test would take about 256 s but only 100 s of the 10-minute testing budget are left",
                third.get("refused"));
        assertEquals(2, asked.size());
        assertEquals(2, executor.calls());
    }

    @Test
    void aTestThatRunsOverIsCutBetweenLevels() {
        budget = new Budget(clock, 1, Duration.ofMinutes(8));
        executor.warmupTook = Duration.ofSeconds(50);
        executor.levelOverrun = Duration.ofSeconds(15);
        // estimate 10 + 2 x 33 = 76 s fits the 120 s left; really 50 + 45 = 95 s after the first level
        Map<String, Object> r = tool(true).invoke(args("POST /checkout", List.of(10, 25), 30));
        assertEquals(true, r.get("ran"));
        assertEquals(1, ((List<?>) r.get("levels")).size());
        assertEquals(List.of(25), r.get("notRunTimeBudget"));
        assertTrue(progress().contains("Stopping: the 10-minute testing budget would run out.\n"), progress());
        assertEquals(Map.of("testsLeft", 3, "secondsLeft", 25L), r.get("budget"));
    }

    @Test
    void capsAndWrongArgumentsAreRefusedBeforeAsking() {
        StepUpTool t = tool(true);
        List<Map<String, Object>> bad = List.of(
                args("POST /checkout", List.of(201), 30),
                args("POST /checkout", List.of(25, 10), 30),
                args("POST /checkout", List.of(0, 10), 30),
                args("POST /checkout", List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), 30),
                args("POST /checkout", List.of(10), 4),
                args("POST /checkout", List.of(10), 121),
                args("POST /nope", List.of(10), 30),
                args("GET /orders/{id}", List.of(10), 30),
                Map.of("page", "POST /checkout", "levels", "10,25", "secondsPerLevel", 30),
                Map.of("page", "POST /checkout", "levels", List.of(10), "secondsPerLevel", 2.5));
        for (Map<String, Object> a : bad) {
            Map<String, Object> r = t.invoke(a);
            assertTrue(r.containsKey("error"), a + " -> " + r);
        }
        Map<String, Object> far = tool("http://10.0.0.1:8080", true).invoke(args("POST /checkout", List.of(10), 30));
        assertTrue(((String) far.get("error")).startsWith("not run:"), far.toString());
        assertEquals(0, asked.size());
        assertEquals(0, executor.calls());
        assertEquals(5, budget.testsLeft());
    }

    @Test
    void rateLimitedAnswersAreCountedSeparatelyAndAreNoBreakingPoint() {
        executor = new ScriptedExecutor(clock, users -> users < 50
                ? ScriptedExecutor.result(1000L * users, 0, 0, 20, 40)
                : ScriptedExecutor.result(2000, 0, 900, 21, 42));
        Map<String, Object> r = tool(true).invoke(args("POST /checkout", List.of(10, 50), 10));
        Map<?, ?> top = (Map<?, ?>) ((List<?>) r.get("levels")).get(1);
        assertEquals(900L, top.get("rateLimited"));
        assertEquals(0L, top.get("errors"));
        assertNull(r.get("breakingPoint"));
        Map<?, ?> seen = (Map<?, ?>) r.get("rateLimiterSeen");
        assertEquals(50, seen.get("atUsers"));
        assertTrue(((String) seen.get("note")).contains("tested with the rate limiter on"));
        assertTrue(progress().contains("Testing 50 users... done: avg 21 ms, 0 errors, 900 rate-limited\n"), progress());
    }

    @Test
    void aGetPageGetsNoBody() {
        tool(true).invoke(args("GET /cart", List.of(5), 5));
        assertNull(executor.runs.get(0).request().body());
    }

    @Test
    void theEstimateCountsWarmupLevelsAndOverhead() {
        assertEquals(Duration.ofSeconds(10 + 4 * 33), StepUpTool.estimate(4, 30));
    }

    @Test
    void errorsAreSplitByClassInTheProgressLineAndTheResult() {
        long ms = 1_000_000L;
        executor = new ScriptedExecutor(clock, users -> new com.proofix.runner.angio.LoadGenerator.Result(0,
                java.time.Duration.ofSeconds(30).toNanos(), 1000, 747, 253, Map.of("404", 240L, "400", 10L, "500", 2L, "timeout", 1L),
                new com.proofix.runner.angio.LatencyStats(1000, 12 * ms, 12 * ms, 20 * ms, 40 * ms, 40 * ms), 33.3, false, 0, Map.of()));
        Map<String, Object> r = tool(true).invoke(args("POST /checkout", List.of(10), 30));
        assertTrue(progress().contains("Testing 10 users... done: avg 12 ms, 253 errors (4xx 250, 5xx 2, timeout 1)\n"), progress());
        Map<?, ?> level = (Map<?, ?>) ((List<?>) r.get("levels")).get(0);
        assertEquals(253L, level.get("errors"));
        assertEquals(Map.of("4xx", 250L, "5xx", 2L, "timeout", 1L), level.get("errorsByClass"));
    }

    @Test
    void theClassesOfTheRunnersErrorKinds() {
        assertEquals(Map.of("4xx", 3L, "5xx", 1L, "io-error", 4L, "timeout", 2L),
                StepUpTool.errorClasses(Map.of("404", 2L, "401", 1L, "503", 1L, "io-error", 4L, "timeout", 2L)));
        assertEquals(Map.of(), StepUpTool.errorClasses(null));
        assertEquals("4xx 250", StepUpTool.errorSplit(Map.of("4xx", 250L)));
        assertEquals("", StepUpTool.errorSplit(Map.of()));
    }
}
