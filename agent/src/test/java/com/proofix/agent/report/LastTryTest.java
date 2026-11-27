package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.experiment.Comparison;
import com.proofix.agent.experiment.Experiments;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.tools.ChatRuns;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import com.proofix.runner.graph.store.RunQueries;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The report's last try never crashes. The real sequence of 27 Nov (synthetic ids of the same shape):
 * a step-up and a pool experiment ran, the first submit_report was refused, and every later one (whose
 * rootCause had no status) failed with a NullPointerException. Then one test per field left out.
 */
class LastTryTest {

    @TempDir
    Path tmp;

    static final String PAGE = "POST /checkout";
    static final String PAGE_NODE = "Endpoint:POST /checkout";
    static final String BASE_25 = "20261127-120000-a1b2c3-users-025";
    static final String BASE_50 = "20261127-120000-a1b2c3-users-050";
    static final String EXP_50 = "20261127-120100-d4e5f6-users-050";

    private ReportTool tool;
    private ByteArrayOutputStream out;
    private final List<String> checks = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        TestMap.addRun(graph, TestMap.freshLevel(BASE_25, 25));
        TestMap.addRun(graph, TestMap.freshLevel(BASE_50, 50)); // avg 420, wait 333 ms, database 77 ms
        TestMap.addRun(graph, ExperimentReportTest.run(EXP_50, 213, 0, 202)); // pool 50: no wait, database 202 ms
        Ledger ledger = new Ledger();
        StepUps stepUps = new StepUps();
        ChatRuns chatRuns = new ChatRuns();
        Experiments experiments = new Experiments();
        Map<String, Object> stepup = Map.of("ran", true, "page", PAGE, "secondsPerLevel", 20, "levels",
                List.of(level(BASE_25, 300, 284.3), level(BASE_50, 420, 499)), "runIds", List.of(BASE_25, BASE_50));
        for (Consumer<Map<String, Object>> c : List.<Consumer<Map<String, Object>>>of(stepUps::add, chatRuns::add, ledger::addToolResult)) {
            c.accept(stepup);
        }
        Comparison.Result cmp = Comparison.compare(List.of(level(BASE_25, 300, 284.3), level(BASE_50, 420, 499)),
                List.of(level(null, 150, 200), level(EXP_50, 213, 260)), id -> {
                    try {
                        return RunQueries.hotspots(graph, "POST", "/checkout", id);
                    } catch (Exception e) {
                        return null;
                    }
                }, new Comparison.Change("pool", 50, 10, 500));
        Map<String, Object> experiment = new LinkedHashMap<>(Map.of("ran", true, "page", PAGE, "setting", Settings.POOL, "value", 50,
                "current", 10, "baselineRunIds", List.of(BASE_25, BASE_50), "experimentRunIds", List.of(EXP_50)));
        experiment.putAll(cmp.toJson());
        chatRuns.add(experiment);
        ledger.addToolResult(experiment);
        experiments.add(experiment);
        ReportValidator validator = new ReportValidator(graph, ledger, stepUps, new Target(500, Target.Source.CHAT), chatRuns);
        validator.setExperiments(experiments);
        out = new ByteArrayOutputStream();
        tool = new ReportTool(validator, new PrintStream(out, true, StandardCharsets.UTF_8), new ReportTool.Sink() {
            @Override
            public void printed(Report r, boolean verified, String rendered) { }

            @Override
            public void checked(int attempt, List<String> failed, String action) {
                checks.add(attempt + " " + action);
            }
        });
    }

    static Map<String, Object> level(String runId, double avg, double p95) {
        Map<String, Object> m = new HashMap<>(Map.of("users", runId == null || runId.endsWith("025") ? 25 : 50, "requests", 1000,
                "avgMs", avg, "p95Ms", p95, "errors", 0, "errorShare", 0.0, "rateLimited", 0));
        if (runId != null) m.put("runId", runId);
        return m;
    }

    static Map<String, Object> ref(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static Map<String, Object> claim(String text, Object... refs) {
        Map<String, Object> m = new HashMap<>();
        if (text != null) m.put("text", text);
        m.put("evidence", List.of(refs));
        return m;
    }

    /** The first call of the real run: claims nested inside evidence lists, and a node on a whole-run number. */
    static Map<String, Object> firstCall() {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", PAGE);
        a.put("problem", claim("Checkout misses the 500 ms target from 50 users.",
                claim("At 50 users the slowest 5% reached 499 ms.", ref("metric", "p95Ms", "value", 499, "runId", BASE_50, "node", PAGE_NODE))));
        Map<String, Object> rc = claim("Each request makes 53 database calls.",
                claim("53 calls.", ref("metric", "callsPerRequest", "value", 53, "runId", BASE_50, "node", TestMap.POSTGRES)));
        rc.put("status", "measured");
        a.put("rootCause", rc);
        a.put("evidence", List.of(claim("At 50 users the slowest 5% reached 499 ms.",
                ref("metric", "p95Ms", "value", 499, "runId", BASE_50, "node", PAGE_NODE))));
        a.put("proposedFix", claim("Load the records in one query.", claim("the step", ref("node", TestMap.SERVICE))));
        a.put("limits", List.of("one page only"));
        a.put("stillUnknown", List.of("other pages"));
        return a;
    }

    /** The second call of the real run: rootCause without a status, the problem's evidence without a metric. */
    static Map<String, Object> lastCall() {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", PAGE);
        a.put("problem", claim("Checkout cannot handle 100 users under the 500 ms target, failing at 50 users with 499 ms.",
                ref("value", 499, "runId", BASE_50)));
        a.put("rootCause", claim("Each request makes 53 database calls (N+1).",
                ref("runId", BASE_50, "metric", "callsPerRequest", "node", TestMap.POSTGRES, "value", 53)));
        a.put("evidence", List.of(claim("At 50 users the slowest 5% response time reached 499 ms.",
                ref("value", 499, "runId", BASE_50, "metric", "p95Ms"))));
        a.put("proposedFix", claim("Load the records in one query in CheckoutService.checkout.", ref("node", TestMap.SERVICE)));
        a.put("limits", List.of("one page only"));
        a.put("stillUnknown", List.of("other pages"));
        return a;
    }

    private String shown() {
        return out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** One refused try, then {@code last}: never an exception, always shown. */
    private Map<String, Object> lastTry(Map<String, Object> last) {
        Map<String, Object> first = tool.invoke(firstCall());
        assertEquals(false, first.get("accepted"), first.toString());
        Map<String, Object> r = tool.invoke(last);
        assertFalse(r.containsKey("error"), "no exception on the last try: " + r);
        assertEquals(true, r.get("accepted"), r.toString());
        return r;
    }

    @Test
    void theRealSequenceRefusedOnceThenTheLastTryWithAnExperimentPresent() {
        Map<String, Object> r = lastTry(lastCall());
        String o = shown();
        assertTrue(o.contains("Root cause (hypothesis)\n  Each request makes 53 database calls (N+1)."), o);
        assertTrue(o.contains("Problem\n  " + Report.Claim.REMOVED_TEXT), "its evidence had no metric: " + o);
        assertTrue(o.contains(ReportRenderer.EXPERIMENT + "\n  database connection pool size = 50 (was 10): QUEUE_MOVED"), o);
        assertTrue(r.get("notes").toString().contains("rootCause had no status: DevBuddy treats it as a hypothesis"), r.toString());
        assertEquals(List.of("1 sent back", "2 shown, failing claims removed"), checks);
    }

    @Test
    void aMissingStatusIsAHypothesisWithANoteAndUsesNoTry() throws Exception {
        Map<String, Object> a = lastCall();
        a.put("problem", claim("At 50 users the slowest 5% take 499 ms.", ref("runId", BASE_50, "metric", "p95Ms", "value", 499)));
        Map<String, Object> r = tool.invoke(a);
        assertEquals(true, r.get("accepted"), "accepted on the first try: " + r);
        assertTrue(shown().contains("Root cause (hypothesis)"), shown());
    }

    @Test
    void afterTheLastTryEveryFurtherCallIsAlreadyFinalWithoutRunningTheValidator() {
        lastTry(lastCall());
        assertEquals(2, tool.checksRun());
        for (int call = 3; call <= 7; call++) {
            Map<String, Object> r = tool.invoke(lastCall());
            assertEquals(Map.of("accepted", false, "note", "The report is already final. Do not call submit_report again; answer "
                    + "the person briefly."), r, "call " + call);
        }
        assertEquals(2, tool.checksRun(), "the validator did not run again");
        assertEquals(1, shown().split("Problem found|Target not met", -1).length - 1, "the report was shown once: " + shown());
    }

    @Test
    void aReportAcceptedOnTheFirstTryEndsTheRoundTooAndAFreshTestOpensANewOne() {
        Map<String, Object> ok = lastCall();
        ok.put("problem", claim("At 50 users the slowest 5% take 499 ms.", ref("runId", BASE_50, "metric", "p95Ms", "value", 499)));
        assertEquals(true, tool.invoke(ok).get("accepted"));
        assertTrue(tool.isFinal());
        assertEquals(ReportTool.ALREADY_FINAL, tool.invoke(ok).get("note"));
        tool.newRound(); // a fresh step-up or experiment returned ran: true
        assertEquals(true, tool.invoke(ok).get("accepted"));
    }

    @Test
    void aCrashEndsTheRound() {
        tool.markFinal(); // what the chat's crash reporter does for submit_report
        assertEquals(ReportTool.ALREADY_FINAL, tool.invoke(lastCall()).get("note"));
        assertEquals(0, tool.checksRun());
    }

    @Test
    void theFreshStepUpRefusalIsNoTryAndEndsNothing() throws Exception {
        Map<String, Object> other = lastCall();
        other.put("page", "GET /cart");
        assertEquals(ReportValidator.FRESH_FIRST, tool.invoke(other).get("error"));
        assertFalse(tool.isFinal());
        assertEquals(0, tool.checksRun());
        assertEquals(false, tool.invoke(firstCall()).get("accepted"), "the first real try is still the one sent back");
    }

    @Test
    void theDeclarationRequiresTheRootCauseStatusWithItsTwoValues() {
        var rootCause = tool.declaration().orElseThrow().parameters().orElseThrow().properties().orElseThrow().get("rootCause");
        assertEquals(List.of("text", "evidence", "status"), rootCause.required().orElseThrow());
        assertEquals(List.of("measured", "hypothesis"), rootCause.properties().orElseThrow().get("status").enum_().orElseThrow());
        assertEquals(List.of(), com.proofix.agent.tools.DeclarationRules.check(tool.declaration().orElseThrow()), "Gemini's rules");
    }

    @Test
    void anUnknownStatusStaysAShapeProblem() {
        Map<String, Object> a = lastCall();
        Map<String, Object> rc = new HashMap<>((Map<String, Object>) a.get("rootCause"));
        rc.put("status", "likely");
        a.put("rootCause", rc);
        Map<String, Object> r = tool.invoke(a);
        assertEquals(false, r.get("accepted"));
        assertTrue(r.get("problems").toString().contains("rootCause.status must be \"measured\" or \"hypothesis\""), r.toString());
    }

    @Test
    void theRootCauseIsRemovedOnTheLastTry() {
        Map<String, Object> a = lastCall();
        a.put("rootCause", claim("Each request makes 99 database calls.", ref("runId", BASE_50, "metric", "callsPerRequest",
                "node", TestMap.POSTGRES, "value", 99)));
        lastTry(a);
        assertTrue(shown().contains("Root cause\n  " + Report.Claim.REMOVED_TEXT + "\n  " + ReportRenderer.NOT_ESTABLISHED), shown());
    }

    @Test
    void theFixIsRemovedOnTheLastTry() {
        Map<String, Object> a = lastCall();
        a.put("proposedFix", claim("Load the records in one query.", ref("node", "Method:not.on.TheMap()")));
        lastTry(a);
        assertTrue(shown().contains("Proposed fix (proposed, untested)\n  " + Report.Claim.REMOVED_TEXT), shown());
    }

    @Test
    void aFixCutThatLeavesTheFixEmpty() {
        Map<String, Object> a = lastCall();
        a.put("proposedFix", claim("Increase the connection pool to 50.", ref("node", TestMap.POOL)));
        lastTry(a);
        assertTrue(shown().contains("(DevBuddy removed the part about the database connection pool size"), shown());
    }

    @Test
    void anEvidenceItemWithoutAMetricAndAProblemWithoutEvidence() {
        Map<String, Object> a = lastCall();
        a.put("evidence", List.of(claim("Slow.", ref("runId", BASE_50))));
        a.put("problem", Map.of("text", "Checkout is slow."));
        lastTry(a);
        assertTrue(shown().contains("Problem\n"), shown());
    }

    @Test
    void everyOptionalFieldLeftOutOnTheLastTryNeverThrows() {
        List<Consumer<Map<String, Object>>> leaveOut = new ArrayList<>();
        for (String k : List.of("problem", "rootCause", "evidence", "proposedFix", "limits", "stillUnknown", "page", "shape")) {
            leaveOut.add(a -> a.remove(k));
        }
        for (String claimField : List.of("problem", "rootCause", "proposedFix")) {
            for (String k : List.of("text", "evidence", "status")) {
                leaveOut.add(a -> {
                    Map<String, Object> c = new HashMap<>((Map<String, Object>) a.get(claimField));
                    c.remove(k);
                    a.put(claimField, c);
                });
            }
        }
        for (String k : List.of("runId", "metric", "node", "value")) { // each field of every reference
            leaveOut.add(a -> {
                Map<String, Object> rc = new HashMap<>((Map<String, Object>) a.get("rootCause"));
                Map<String, Object> ref = new HashMap<>((Map<String, Object>) ((List<?>) rc.get("evidence")).get(0));
                ref.remove(k);
                rc.put("evidence", List.of(ref));
                a.put("rootCause", rc);
            });
        }
        leaveOut.add(a -> a.put("evidence", List.of()));
        leaveOut.add(a -> a.put("rootCause", Map.of("text", "x", "evidence", List.of(Map.of()))));
        int n = 0;
        for (Consumer<Map<String, Object>> change : leaveOut) {
            tool.reset();
            Map<String, Object> a = lastCall();
            change.accept(a);
            Map<String, Object> first = tool.invoke(firstCall());
            assertEquals(false, first.get("accepted"));
            Map<String, Object> r = tool.invoke(a);
            assertFalse(String.valueOf(r.get("error")).contains("unexpectedly"), "case " + n + ": " + r);
            n++;
        }
    }

    @Test
    void theHealthyShapesOptionalFieldsLeftOutNeverThrow() {
        for (String k : List.of("verdict", "whyItHoldsUp", "watchOuts", "limits", "evidence")) {
            tool.reset();
            Map<String, Object> a = new HashMap<>();
            a.put("shape", "healthy");
            a.put("page", PAGE);
            a.put("verdict", claim("No problem found up to 25 users.", ref("runId", BASE_25, "metric", "users", "value", 25)));
            a.put("whyItHoldsUp", List.of(claim("420 ms on average.", ref("runId", BASE_25, "metric", "avgMs", "value", 420))));
            a.put("evidence", List.of(claim("420 ms on average.", ref("runId", BASE_25, "metric", "avgMs", "value", 420))));
            a.put("limits", List.of("one page"));
            a.put("watchOuts", List.of(claim("The wait.", ref("runId", BASE_25, "metric", "selfShare", "node", TestMap.POOL))));
            a.remove(k);
            tool.invoke(firstCall());
            Map<String, Object> r = tool.invoke(a);
            assertFalse(String.valueOf(r.get("error")).contains("unexpectedly"), k + ": " + r);
        }
    }
}
