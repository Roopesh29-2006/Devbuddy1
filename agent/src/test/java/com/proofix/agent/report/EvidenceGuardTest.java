package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The report's evidence guard against the 26 Nov shape (100 users: avg 769 ms, p95 1137 ms, about
 * 53 database calls per checkout, 89.7% waiting for a connection): values, written numbers,
 * percent/share, the measured-to-hypothesis downgrade, the untested fix, the code's proof and
 * verdict, removal after one retry.
 */
class EvidenceGuardTest {

    @TempDir
    Path tmp;

    static final String RUN = "20261126-201500-abcdef-users-100";

    private Ledger ledger;
    private StepUps stepUps;
    private Target target;
    private ReportValidator validator;
    private ByteArrayOutputStream out;
    private List<String> checks;
    private ReportTool tool;

    static Map<String, Object> level(int users, double avg, double p95) {
        return Map.of("users", users, "requests", 1000, "avgMs", avg, "p95Ms", p95, "errors", 0, "errorShare", 0.0, "rateLimited", 0);
    }

    @BeforeEach
    void setUp() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        TestMap.addRun(graph, TestMap.nightRun(RUN, 100, 769, 1137));
        Map<String, Object> stepup = Map.of("ran", true, "page", "POST /checkout", "levels",
                List.of(level(10, 77, 120), level(25, 150, 260), level(50, 330, 610), level(100, 769, 1137)));
        ledger = new Ledger();
        ledger.addToolResult(stepup);
        stepUps = new StepUps();
        stepUps.add(stepup);
        target = new Target();
        validator = new ReportValidator(graph, ledger, stepUps, target);
        out = new ByteArrayOutputStream();
        checks = new ArrayList<>();
        tool = new ReportTool(validator, new PrintStream(out, true, StandardCharsets.UTF_8), new ReportTool.Sink() {
            @Override
            public void printed(Report r, boolean verified, String rendered) { }

            @Override
            public void checked(int attempt, List<String> failed, String action) {
                checks.add(attempt + " " + action + " " + failed);
            }
        });
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    static Map<String, Object> ref(String metric, String node, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("runId", RUN);
        m.put("metric", metric);
        if (node != null) m.put("node", node);
        if (value != null) m.put("value", value);
        return m;
    }

    static Map<String, Object> claim(String text, Object... refs) {
        return Map.of("text", text, "evidence", List.of(refs));
    }

    /** The report of the night: the pool named the measured cause, with the problem's own numbers. */
    static Map<String, Object> poolReport(String waitText, Object waitValue) {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", "POST /checkout");
        a.put("problem", claim("At 100 users the slowest 5% take 1137 ms.", ref("p95Ms", null, 1137)));
        Map<String, Object> rc = new HashMap<>(claim("The pool of 10 is too small: requests wait " + waitText + " of the time.",
                ref("selfShare", TestMap.POOL, waitValue)));
        rc.put("status", "measured");
        a.put("rootCause", rc);
        a.put("evidence", List.of(claim("Average 769 ms at 100 users.", ref("avgMs", null, 769))));
        a.put("proposedFix", claim("Increase the pool size to 50.", Map.of("node", TestMap.POOL)));
        a.put("proof", List.of(claim("The wait is 89.7% of the time.", ref("selfShare", TestMap.POOL, 0.897))));
        a.put("limits", List.of("one page only"));
        return a;
    }

    @Test
    void matchingValuesAndNumbersPass() throws Exception {
        ReportValidator.Result r = validator.check(poolReport("89.7%", 0.897));
        assertEquals(List.of(), r.messages());
        assertTrue(r.ok());
    }

    @Test
    void percentAndShareAreBothAccepted() throws Exception {
        assertTrue(validator.check(poolReport("89.7%", 89.7)).ok(), "value written as a percent");
        assertTrue(validator.check(poolReport("90%", 0.9)).ok(), "rounded");
    }

    @Test
    void aWrongNumberInTheTextOrAWrongValueFails() throws Exception {
        assertEquals(List.of("rootCause: numbers not backed by the measurements: 95%"),
                validator.check(poolReport("95%", 0.897)).messages());
        assertEquals(List.of("rootCause: value 0.95 of selfShare of " + TestMap.POOL + " in run " + RUN
                + " does not match the measured 0.897"), validator.check(poolReport("89.7%", 0.95)).messages());
        Map<String, Object> a = poolReport("89.7%", 0.897);
        a.put("evidence", List.of(claim("Average 800 ms at 100 users.", ref("avgMs", null, 800))));
        assertEquals(List.of("evidence[0]: value 800 of avgMs in run " + RUN + " does not match the measured 769",
                "evidence[0]: numbers not backed by the measurements: 800 ms"), validator.check(a).messages());
    }

    @Test
    void numbersThePersonTypedAreNotMeasurementsInAReport() throws Exception {
        ledger.addTyped("is it 95% waiting? 300 shoppers?");
        Map<String, Object> a = poolReport("89.7%", 0.897);
        a.put("evidence", List.of(claim("Not tested at 300 users.", ref("users", null, null))));
        assertEquals(List.of("evidence[0]: numbers not backed by the measurements: 300"), validator.check(a).messages());
    }

    @Test
    void aSymptomAloneIsNeverAMeasuredRootCause() throws Exception {
        ReportValidator.Result r = validator.check(poolReport("89.7%", 0.897));
        assertTrue(r.downgraded());
        assertEquals("hypothesis", r.report().rootCause().status());
        assertTrue(r.notes().get(0).startsWith("rootCause: " + ReportValidator.DOWNGRADED), r.notes().toString());
    }

    @Test
    void aMeasuredRootCauseCitingAPossibleCauseFindingStays() throws Exception {
        Map<String, Object> a = poolReport("89.7%", 0.897);
        Map<String, Object> rc = new HashMap<>(claim("About 53 database calls per checkout, one per item.",
                ref("callsPerRequest", TestMap.POSTGRES, 52.6)));
        rc.put("status", "measured");
        a.put("rootCause", rc);
        ReportValidator.Result r = validator.check(a);
        assertEquals(List.of(), r.messages());
        assertFalse(r.downgraded());
        assertEquals("measured", r.report().rootCause().status());
    }

    @Test
    void theFixIsAlwaysProposedUntestedAndTheProofIsOurs() throws Exception {
        tool.invoke(poolReport("89.7%", 0.897));
        String o = output();
        assertEquals("proposed (untested)", validator.check(poolReport("89.7%", 0.897)).report().proposedFix().status());
        assertTrue(o.contains("Proposed fix (proposed, untested)\n  Increase the pool size to 50.\n"), o);
        assertTrue(o.contains("Proof\n  Not yet tested - no before/after run of a fix.\n"), o);
        assertFalse(o.contains("The wait is 89.7% of the time."), "the model's proof is ignored: " + o);
    }

    @Test
    void theCodesVerdictIsAtTheTopOfBothShapes() throws Exception {
        tool.invoke(poolReport("89.7%", 0.897));
        String o = output();
        assertTrue(o.contains("Target not met - POST /checkout\n" + "=".repeat(60) + "\nMeasured against the target (DevBuddy)\n"
                + "  Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100 (1137 ms).\n"), o);

        target.set(2000, Target.Source.CHAT);
        tool.reset();
        out.reset();
        Map<String, Object> h = new HashMap<>();
        h.put("shape", "healthy");
        h.put("page", "POST /checkout");
        h.put("verdict", claim("No problem found up to 100 users.", ref("users", null, 100)));
        h.put("whyItHoldsUp", List.of(claim("The slowest 5% stayed at 1137 ms at 100 users.", ref("p95Ms", null, 1137))));
        h.put("evidence", List.of(claim("Average 769 ms.", ref("avgMs", null, 769))));
        h.put("limits", List.of("one page only"));
        h.put("watchOuts", List.of(claim("The wait for a connection is 89.7% of the time.", ref("selfShare", TestMap.POOL, 0.897))));
        assertEquals(true, tool.invoke(h).get("verified"));
        assertTrue(output().contains("No problem found - POST /checkout\n" + "=".repeat(60) + "\nMeasured against the target (DevBuddy)\n"
                + "  Meets the target (slowest 5% under 2000 ms) at every level tested, up to 100 users.\n"), output());
    }

    @Test
    void aHealthyReportWhileTheTargetIsMissedIsSentBackAndTheHeadingSaysSo() throws Exception {
        Map<String, Object> h = new HashMap<>();
        h.put("shape", "healthy");
        h.put("page", "POST /checkout");
        h.put("verdict", claim("Yes, it can handle 100 shoppers.", ref("errors", null, 0)));
        h.put("whyItHoldsUp", List.of(claim("0 errors at 100 users.", ref("errors", null, 0))));
        h.put("evidence", List.of(claim("Average 769 ms.", ref("avgMs", null, 769))));
        h.put("limits", List.of("one page only"));
        h.put("watchOuts", List.of(claim("The pool.", Map.of("node", TestMap.POOL))));
        Map<String, Object> first = tool.invoke(h);
        assertEquals(false, first.get("accepted"));
        assertEquals(List.of("the measurements miss the response-time target (Meets the target (slowest 5% under 1000 ms) up to "
                + "50 users; not at 100 (1137 ms).): use shape \"problem\""), first.get("problems"));
        tool.invoke(h);
        assertTrue(output().contains("Target not met - POST /checkout"), output());
        assertFalse(output().contains("No problem found"), output());
    }

    @Test
    void aWrongNumberGetsOneRetryThenItsClaimIsRemovedVisibly() throws Exception {
        Map<String, Object> first = tool.invoke(poolReport("95%", 0.897));
        assertEquals(false, first.get("accepted"));
        assertEquals(List.of("rootCause: numbers not backed by the measurements: 95%"), first.get("problems"));
        assertEquals("", output(), "nothing shown after the first try");

        Map<String, Object> second = tool.invoke(poolReport("95%", 0.897));
        assertEquals(true, second.get("accepted"));
        String o = output();
        assertTrue(o.contains("Root cause\n  Removed: a claim not backed by measurements.\n  Not established by the measurements.\n"), o);
        assertFalse(o.contains("95%"), o);
        assertEquals(List.of("1 sent back [rootCause: numbers not backed by the measurements: 95%]",
                "2 shown, failing claims removed [rootCause: numbers not backed by the measurements: 95%]"), checks);
    }
}
