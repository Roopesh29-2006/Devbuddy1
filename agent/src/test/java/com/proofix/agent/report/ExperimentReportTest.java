package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.experiment.Comparison;
import com.proofix.agent.experiment.Experiments;
import com.proofix.agent.findings.Finding;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.tools.ChatRuns;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import com.proofix.runner.graph.store.RunQueries;
import com.proofix.runner.graph.store.RunStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An experiment in the report: its code-written section, its finding, and the rule about the settings it ruled out. */
class ExperimentReportTest {

    @TempDir
    Path tmp;

    static final String PAGE = "POST /checkout";
    static final String BASE = "20261127-090000-aaaaaa-users-050";
    static final String EXP = "20261127-091000-bbbbbb-users-050";

    private Path graph;
    private Ledger ledger;
    private ReportValidator validator;
    private ReportTool tool;
    private Experiments experiments;
    private ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        graph = TestMap.write(tmp.resolve("map.rl"));
        ledger = new Ledger();
        StepUps stepUps = new StepUps();
        ChatRuns chatRuns = new ChatRuns();
        Map<String, Object> baseline = Map.of("ran", true, "page", PAGE, "secondsPerLevel", 20, "levels",
                List.of(level(BASE, 420)), "runIds", List.of(BASE));
        stepUps.add(baseline);
        chatRuns.add(baseline);
        ledger.addToolResult(baseline);
        experiments = new Experiments();
        validator = new ReportValidator(graph, ledger, stepUps, new Target(), chatRuns);
        validator.setExperiments(experiments);
        out = new ByteArrayOutputStream();
        tool = new ReportTool(validator, new PrintStream(out, true, StandardCharsets.UTF_8), (r, v, t) -> { });
        chatRuns.add(Map.of("experimentRunIds", List.of(EXP)));
    }

    static Map<String, Object> level(String runId, double avg) {
        return Map.of("users", 50, "requests", 1000, "avgMs", avg, "p95Ms", avg * 1.2, "errors", 0, "errorShare", 0.0,
                "rateLimited", 0, "runId", runId);
    }

    /** Puts the baseline and experiment runs on the map, and the run_experiment result in the chat. */
    private Map<String, Object> experiment(double avg, double wait, double db, double baseWait) throws Exception {
        RunStore.RunData b = TestMap.freshLevel(BASE, 50);
        if (baseWait != 333) b = run(BASE, 420, baseWait, 77);
        TestMap.addRun(graph, b);
        TestMap.addRun(graph, run(EXP, avg, wait, db));
        Comparison.Result c = Comparison.compare(List.of(level(BASE, 420)), List.of(level(EXP, avg)),
                id -> {
                    try {
                        return RunQueries.hotspots(graph, "POST", "/checkout", id);
                    } catch (Exception e) {
                        return null;
                    }
                }, new Comparison.Change("pool", 50, 10, 1000));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("page", PAGE);
        result.put("setting", Settings.POOL);
        result.put("value", 50);
        result.put("current", 10);
        result.put("ran", true);
        result.put("baselineRunIds", List.of(BASE));
        result.put("experimentRunIds", List.of(EXP));
        result.putAll(c.toJson());
        experiments.add(result);
        ledger.addToolResult(result);
        return result;
    }

    static RunStore.RunData run(String id, double avg, double wait, double db) {
        return new RunStore.RunData(id, "stepup-level", TestMap.CHECKOUT, 50, 30.0, "2026-11-27T09:10:00Z", 0.1, 329, 3290,
                avg, avg * 1.2, 0, "2.33.1", 2.8, 0.007,
                List.of(new RunStore.Measured(TestMap.SERVICE, 1, 80.0, 1.2, 0.003, 329, false),
                        new RunStore.Measured(TestMap.REPO, 50, 70.0, 3.0, 0.007, 16450, false)),
                List.of(new RunStore.Observed(TestMap.POSTGRES, 53, db, db / avg)),
                0.01, Map.of("INTERNAL", 0.01),
                List.of(new RunStore.Pooled(TestMap.POOL, 1, wait, wait, wait / avg, 329)), 50L, "start-script override", 0L);
    }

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

    static Map<String, Object> report(String fix, String rootCauseText, Map<String, Object> rootCauseRef, String status) {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", PAGE);
        a.put("problem", claim("At 50 users the average is 420 ms.", ref(BASE, "avgMs", null, 420)));
        Map<String, Object> rc = new HashMap<>(claim(rootCauseText, rootCauseRef));
        rc.put("status", status);
        a.put("rootCause", rc);
        a.put("evidence", List.of(claim("53 database calls per request.", ref(BASE, "callsPerRequest", TestMap.POSTGRES, 53))));
        a.put("proposedFix", claim(fix, Map.of("node", TestMap.SERVICE)));
        return a;
    }

    static Map<String, Object> workPerRequest(String fix) {
        return report(fix, "Each request makes 53 database calls (N+1).", ref(BASE, "callsPerRequest", TestMap.POSTGRES, 53), "measured");
    }

    private String shown() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void afterQueueMovedTheReportHasTheCodesExperimentSectionAndThePoolPartOfTheFixIsRemoved() throws Exception {
        Map<String, Object> result = experiment(213, 0, 202, 333);
        assertEquals("QUEUE_MOVED", result.get("classification"));
        String fix = "Load the records in one query in CheckoutService.checkout. Also increase the connection pool to 50.";
        Map<String, Object> first = tool.invoke(workPerRequest(fix));
        assertEquals(false, first.get("accepted"));
        assertTrue(first.get("problems").toString().contains("proposedFix: suggests changing the database connection pool size, but "
                + "DevBuddy's experiment showed it is not the cause (QUEUE_MOVED): A bigger pool (50 instead of 10)"), first.toString());
        Map<String, Object> second = tool.invoke(workPerRequest(fix));
        assertEquals(true, second.get("accepted"));
        String o = shown();
        assertTrue(o.contains("Proposed fix (proposed, untested)\n  Load the records in one query in CheckoutService.checkout.\n"), o);
        assertTrue(o.contains("  (DevBuddy removed the part about the database connection pool size: the experiment showed it is not "
                + "the cause.)\n"), o);
        assertFalse(o.contains("increase the connection pool"), o);
        assertTrue(o.contains("Experiment (DevBuddy)\n  database connection pool size = 50 (was 10): QUEUE_MOVED\n  "
                + "A bigger pool (50 instead of 10) improved the slowest 5% at 50 users from 499 to 256 ms, within your 1000 ms target. Database time per request rose from 77 to 202 ms and the connection wait fell from 80% to 0% of the time, so the wait moved into the database. More connections do not remove the work per request.\n  Runs: baseline " + BASE
                + ", experiment " + EXP + "\n"), o);
        assertTrue(o.contains("Root cause (measured)\n  Each request makes 53 database calls (N+1)."), o);
        assertTrue(o.contains("Proof\n  " + ReportRenderer.NOT_YET_TESTED + "\n"), "an experiment tests a guess, not a fix: " + o);
    }

    @Test
    void aSentenceThatMixesTheFixAndThePoolIsRemovedWhole() throws Exception {
        experiment(213, 0, 202, 333);
        String fix = "Batch the query and increase the pool.";
        tool.invoke(workPerRequest(fix));
        tool.invoke(workPerRequest(fix));
        String o = shown();
        assertTrue(o.contains("Proposed fix (proposed, untested)\n  " + Report.Claim.REMOVED_TEXT + "\n  " + ReportRenderer.NOT_ESTABLISHED
                + "\n  (DevBuddy removed the part about the database connection pool size"), o);
    }

    @Test
    void aFixWithoutThePoolIsAcceptedAtOnce() throws Exception {
        experiment(213, 0, 202, 333);
        Map<String, Object> r = tool.invoke(workPerRequest("Load the records in one query; do not increase the pool."));
        assertEquals(true, r.get("accepted"), r.toString());
        assertEquals(true, r.get("verified"));
        assertFalse(r.containsKey("removedClaims"), r.toString());
    }

    @Test
    void afterCapacityThePoolMayBeTheFixAndAMeasuredCause() throws Exception {
        Map<String, Object> result = experiment(250, 20, 80, 333);
        assertEquals("CAPACITY", result.get("classification"));
        Map<String, Object> a = report("Increase the connection pool to 50.", "Too few connections: with a pool of 50 the wait fell "
                + "from 333 ms to 20 ms per request.", ref(EXP, "selfMsPerRequest", TestMap.POOL, 20), "measured");
        Map<String, Object> r = tool.invoke(a);
        assertEquals(true, r.get("accepted"), r.toString());
        assertFalse(r.containsKey("removedClaims"), r.toString());
        assertFalse(shown().contains(ReportValidator.DOWNGRADED), "the experiment's finding is a possible cause: " + shown());
        assertTrue(shown().contains("Proposed fix (proposed, untested)\n  Increase the connection pool to 50.\n"), shown());
    }

    @Test
    void afterNoEffectThePoolIsNotTheBottleneck() throws Exception {
        Map<String, Object> result = experiment(410, 70, 78, 80);
        assertEquals("NO_EFFECT", result.get("classification"), result.toString());
        tool.invoke(workPerRequest("Load the records in one query. Raise the pool size."));
        tool.invoke(workPerRequest("Load the records in one query. Raise the pool size."));
        assertTrue(shown().contains("(DevBuddy removed the part about the database connection pool size: the experiment showed it is "
                + "not the bottleneck.)"), shown());
    }

    @Test
    void withoutAnExperimentAPoolFixStaysProposedUntested() throws Exception {
        TestMap.addRun(graph, TestMap.freshLevel(BASE, 50));
        Map<String, Object> r = tool.invoke(workPerRequest("Increase the connection pool to 50."));
        assertEquals(true, r.get("accepted"), r.toString());
        assertFalse(shown().contains(ReportRenderer.EXPERIMENT), "no experiment, no section");
        assertTrue(shown().contains("Proposed fix (proposed, untested)\n  Increase the connection pool to 50.\n"), shown());
    }

    @Test
    void oneClaimMayCompareTheBaselineWithTheExperiment() throws Exception {
        experiment(213, 0, 202, 333);
        Map<String, Object> a = workPerRequest("Load the records in one query.");
        a.put("evidence", List.of(claim("With a pool of 50 the wait fell from 333 ms to 0 ms but database time rose from 77 ms to 202 ms.",
                ref(BASE, "selfMsPerRequest", TestMap.POOL, 333), ref(EXP, "selfMsPerRequest", TestMap.POSTGRES, 202))));
        assertTrue(validator.check(a).ok(), validator.check(a).messages().toString());
    }

    @Test
    void theExperimentsFindingsAndTheSchema() throws Exception {
        experiment(213, 0, 202, 333);
        Finding f = experiments.findings().get(0);
        assertEquals("EXPERIMENT", f.kind());
        assertEquals("not the cause (tested)", f.role());
        assertEquals(List.of(new Finding.Evidence(BASE, "selfMsPerRequest", TestMap.POOL), new Finding.Evidence(EXP, "selfMsPerRequest",
                TestMap.POOL)), f.evidence());
        assertFalse(tool.params().stream().anyMatch(p -> p.name().toLowerCase().contains("experiment")),
                "the model cannot write the Experiment section");
    }
}
