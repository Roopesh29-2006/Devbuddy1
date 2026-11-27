package com.proofix.agent;

import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.findings.Findings;
import com.proofix.agent.report.ReportValidator;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import com.proofix.agent.verdict.Verdict;
import com.proofix.runner.angio.AngioPaths;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The same findings, verdict and evidence guard on an app that has nothing to do with the demo:
 * POST /bookings, 18 database calls per request, 45% waiting for a connection, target 600 ms.
 */
class BookingsFixtureTest {

    @TempDir
    Path tmp;

    static final String RUN = "20261127-090000-abcdef-users-050";

    private Path graph;

    static Map<String, Object> level(int users) {
        return Map.of("users", users, "requests", 1000, "avgMs", BookingsMap.p95(users) / 2.0, "p95Ms", (double) BookingsMap.p95(users),
                "errors", 0, "errorShare", 0.0, "rateLimited", 0);
    }

    static final List<Map<String, Object>> LEVELS = List.of(level(10), level(25), level(50), level(100));

    @BeforeEach
    void setUp() throws Exception {
        graph = BookingsMap.write(tmp.resolve("bookings.rl"));
        TestMap.addRun(graph, BookingsMap.run(RUN, 50, 320, 640));
    }

    @Test
    void findingsComeFromThisAppsNamesAndNumbers() throws Exception {
        List<Finding> f = Findings.forRun(graph, BookingsMap.PAGE, RUN).orElseThrow();
        assertEquals(List.of("MANY_DB_CALLS", "POOL_WAIT"), f.stream().map(Finding::kind).toList());
        assertEquals("About 18 database calls per booking - possible N+1 pattern (one database call per record). Most come from "
                + "SeatRepository.findById (17 per booking).", f.get(0).text());
        assertEquals(Finding.POSSIBLE_CAUSE, f.get(0).role());
        assertEquals("Requests wait for a free database connection (45% of time). This shows the line is full, not why - "
                + "check how long each request holds a connection.", f.get(1).text());
        assertEquals(Finding.SYMPTOM, f.get(1).role());
    }

    @Test
    void theVerdictUsesThisAppsTarget() {
        assertEquals("Meets the target (slowest 5% under 600 ms) up to 25 users; not at 50 (640 ms).",
                Verdict.line(LEVELS, BookingsMap.TARGET_P95_MS));
        assertEquals(25, Verdict.upToUsers(LEVELS, BookingsMap.TARGET_P95_MS));
        assertEquals("Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100 (1500 ms).",
                Verdict.line(LEVELS, Target.DEFAULT_P95_MS), "the default target gives another answer");
    }

    private ReportValidator validator() {
        Ledger ledger = new Ledger();
        Map<String, Object> stepup = Map.of("ran", true, "page", BookingsMap.PAGE, "levels", LEVELS);
        ledger.addToolResult(stepup);
        StepUps s = new StepUps();
        s.add(stepup);
        return new ReportValidator(graph, ledger, s, new Target(BookingsMap.TARGET_P95_MS, Target.Source.OPTION));
    }

    static Map<String, Object> ref(String metric, String node, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("runId", RUN);
        m.put("metric", metric);
        if (node != null) m.put("node", node);
        if (value != null) m.put("value", value);
        return m;
    }

    static Map<String, Object> report(Map<String, Object> rootCause) {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", BookingsMap.PAGE);
        a.put("problem", Map.of("text", "At 50 users the slowest 5% take 640 ms.", "evidence", List.of(ref("p95Ms", null, 640))));
        a.put("rootCause", rootCause);
        a.put("evidence", List.of(Map.of("text", "Requests wait 45% of the time for a connection.",
                "evidence", List.of(ref("selfShare", BookingsMap.POOL, 0.45)))));
        a.put("proposedFix", Map.of("text", "Load the seats in one query.", "evidence", List.of(Map.of("node", BookingsMap.SEATS))));
        a.put("limits", List.of("one page only"));
        return a;
    }

    static Map<String, Object> cause(String text, Map<String, Object> ref) {
        Map<String, Object> rc = new HashMap<>(Map.of("text", text, "evidence", List.of(ref)));
        rc.put("status", "measured");
        return rc;
    }

    @Test
    void theValidatorChecksThisAppsNumbers() throws Exception {
        ReportValidator v = validator();
        ReportValidator.Result good = v.check(report(cause("About 18 database calls per booking, one per seat.",
                ref("callsPerRequest", BookingsMap.POSTGRES, 18))));
        assertEquals(List.of(), good.messages());
        assertEquals("measured", good.report().rootCause().status(), "a possible-cause finding supports it");

        ReportValidator.Result pool = v.check(report(cause("The pool is too small: 45% of the time is waiting.",
                ref("selfShare", BookingsMap.POOL, 0.45))));
        assertEquals(List.of(), pool.messages());
        assertTrue(pool.downgraded(), "a connection wait alone is a symptom");
        assertEquals("hypothesis", pool.report().rootCause().status());

        assertEquals(List.of("rootCause: numbers not backed by the measurements: 50%"),
                v.check(report(cause("Requests wait 50% of the time.", ref("selfShare", BookingsMap.POOL, 0.45)))).messages());
        assertEquals("Meets the target (slowest 5% under 600 ms) up to 25 users; not at 50 (640 ms).", v.verdictLine(BookingsMap.PAGE));
        assertTrue(v.targetMissed(BookingsMap.PAGE));
    }

    @Test
    void aWholeChatOnTheBookingsPage() throws Exception {
        AngioPaths paths = new AngioPaths(tmp.resolve("data"));
        FakeClock clock = new FakeClock();
        ScriptedExecutor executor = new ScriptedExecutor(clock,
                u -> ScriptedExecutor.result(1000L * u, 0, 0, BookingsMap.p95(u) / 2, BookingsMap.p95(u)));
        executor.onLevel = (users, id) -> {
            try {
                TestMap.addRun(graph, BookingsMap.run(id, users, BookingsMap.p95(users) / 2.0, BookingsMap.p95(users)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        String top = "20261126-201501-abcdef-users-100";
        ScriptedLlm model = new ScriptedLlm()
                .call("run_stepup", Map.of("page", BookingsMap.PAGE, "levels", List.of(10, 25, 50, 100), "secondsPerLevel", 20))
                .call("submit_report", Map.of("shape", "problem", "page", BookingsMap.PAGE,
                        "problem", Map.of("text", "At 100 users the slowest 5% take 1500 ms.",
                                "evidence", List.of(Map.of("runId", top, "metric", "p95Ms", "value", 1500))),
                        "rootCause", Map.of("text", "About 18 database calls per booking.", "status", "measured",
                                "evidence", List.of(Map.of("runId", top, "metric", "callsPerRequest", "node", BookingsMap.POSTGRES))),
                        "evidence", List.of(Map.of("text", "45% of the time is waiting for a connection.",
                                "evidence", List.of(Map.of("runId", top, "metric", "selfShare", "node", BookingsMap.POOL)))),
                        "proposedFix", Map.of("text", "Load the seats in one query.", "evidence", List.of(Map.of("node", BookingsMap.SEATS))),
                        "limits", List.of("one page only")))
                .reply("Against your 600 ms target it holds up to 25 users.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        ChatMain.Environment env = new ChatMain.Environment(Map.of("GOOGLE_API_KEY", ChatFlowTest.KEY)::get,
                new BufferedReader(new StringReader("Can bookings handle 100 users?\ny\n\n")), ps, ps, clock, paths, name -> model,
                clock::advance, executor);
        assertEquals(ChatMain.OK, ChatMain.run(new String[] {"chat", "--graph", graph.toString(), "--base-url",
                "http://127.0.0.1:8080", "--target-p95-ms", "600"}, env));
        String o = out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");

        Map<String, Object> stepup = ScriptedLlm.lastToolResult(model.requests.get(1));
        assertEquals("Meets the target (slowest 5% under 600 ms) up to 25 users; not at 50 (640 ms).", stepup.get("verdict"));
        assertEquals(top, stepup.get("findingsFromRunId"));
        assertEquals(List.of("MANY_DB_CALLS", "POOL_WAIT"),
                ((List<?>) stepup.get("findings")).stream().map(f -> ((Map<?, ?>) f).get("kind")).toList());

        assertTrue(o.contains("Target not met - POST /bookings"), o);
        assertTrue(o.contains("  Meets the target (slowest 5% under 600 ms) up to 25 users; not at 50 (640 ms).\n"), o);
        assertTrue(o.contains("Root cause (measured)\n  About 18 database calls per booking.\n"), o);
        assertTrue(o.contains("Proposed fix (proposed, untested)"), o);
        assertTrue(o.contains("Proof\n  Not yet tested - no before/after run of a fix.\n"), o);
        assertTrue(o.contains("DevBuddy> Against your 600 ms target it holds up to 25 users.\n"), o);
        assertFalse(o.contains("Warning:") || o.contains("Removed:"), o);
    }
}
