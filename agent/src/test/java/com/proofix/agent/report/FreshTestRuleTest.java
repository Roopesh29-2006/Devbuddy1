package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.tools.ChatRuns;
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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fresh tests only: no report before this chat's own step-up of the page; runs of earlier chats are
 * history (a claim citing one is treated like an unbacked claim); one claim compares one test session.
 */
class FreshTestRuleTest {

    @TempDir
    Path tmp;

    /** This chat's step-up (two levels of one session) and a run of an earlier chat. */
    static final String OURS_50 = "20261127-090000-aaaaaa-users-050";
    static final String OURS_100 = "20261127-090000-aaaaaa-users-100";
    static final String OLDER_25 = "20261125-101500-bbbbbb-users-025";
    static final String OTHER_SESSION = "20261127-091500-cccccc-users-100";

    private StepUps stepUps;
    private ChatRuns chatRuns;
    private ReportValidator validator;
    private ReportTool tool;
    private ByteArrayOutputStream out;
    private final List<String> checks = new ArrayList<>();

    static Map<String, Object> level(int users, double avg, double p95, String runId) {
        return Map.of("users", users, "requests", 1000, "avgMs", avg, "p95Ms", p95, "errors", 0, "errorShare", 0.0,
                "rateLimited", 0, "runId", runId);
    }

    @BeforeEach
    void setUp() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        TestMap.addRun(graph, TestMap.nightRun(OLDER_25, 25, 300, 520));
        TestMap.addRun(graph, TestMap.nightRun(OURS_50, 50, 330, 610));
        TestMap.addRun(graph, TestMap.nightRun(OURS_100, 100, 769, 1137));
        TestMap.addRun(graph, TestMap.nightRun(OTHER_SESSION, 100, 700, 1100));
        stepUps = new StepUps();
        chatRuns = new ChatRuns();
        Ledger ledger = new Ledger();
        validator = new ReportValidator(graph, ledger, stepUps, new Target(500, Target.Source.CHAT), chatRuns);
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

    private void freshStepUp(String... runIds) {
        List<Object> levels = new ArrayList<>();
        for (String id : runIds) {
            levels.add(id.endsWith("050") ? level(50, 330, 610, id) : level(100, 769, 1137, id));
        }
        Map<String, Object> result = Map.of("ran", true, "page", "POST /checkout", "levels", levels, "runIds", List.of(runIds));
        stepUps.add(result);
        chatRuns.add(result);
    }

    static Map<String, Object> ref(String runId, String metric, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put("runId", runId);
        m.put("metric", metric);
        if (value != null) m.put("value", value);
        return m;
    }

    static Map<String, Object> claim(String text, Object... refs) {
        return Map.of("text", text, "evidence", List.of(refs));
    }

    static Map<String, Object> report(Map<String, Object> problem) {
        Map<String, Object> a = new HashMap<>();
        a.put("shape", "problem");
        a.put("page", "POST /checkout");
        a.put("problem", problem);
        Map<String, Object> rc = new HashMap<>(claim("Requests wait for a connection.", ref(OURS_100, "avgMs", 769)));
        rc.put("status", "hypothesis");
        a.put("rootCause", rc);
        a.put("evidence", List.of(claim("Average 769 ms at 100 users.", ref(OURS_100, "avgMs", 769))));
        a.put("proposedFix", claim("Load the records in one query.", Map.of("node", TestMap.SERVICE)));
        return a;
    }

    @Test
    void aReportBeforeAnyStepUpOfThePageInThisChatIsRefused() throws Exception {
        Map<String, Object> r = tool.invoke(report(claim("At 100 users the slowest 5% take 1137 ms.", ref(OURS_100, "p95Ms", 1137))));
        assertEquals(Map.of("accepted", false, "error",
                "Run a fresh step-up first (run_stepup); saved runs from earlier chats are history only."), r);
        assertEquals("", out.toString(StandardCharsets.UTF_8), "nothing shown");
        assertEquals(List.of("1 refused: no fresh step-up"), checks);

        freshStepUp(OURS_50, OURS_100); // after the step-up the same report is accepted at once: the refusal was no try
        Map<String, Object> again = tool.invoke(report(claim("At 100 users the slowest 5% take 1137 ms.", ref(OURS_100, "p95Ms", 1137))));
        assertEquals(true, again.get("accepted"), again.toString());
        assertEquals(true, again.get("verified"));
        assertFalse(again.containsKey("removedClaims"), again.toString());
    }

    @Test
    void aClaimCitingARunOfAnEarlierChatGetsOneRetryThenIsRemoved() throws Exception {
        freshStepUp(OURS_50, OURS_100);
        Map<String, Object> older = report(claim("At 25 users the slowest 5% took 520 ms.", ref(OLDER_25, "p95Ms", 520)));
        Map<String, Object> first = tool.invoke(older);
        assertEquals(false, first.get("accepted"));
        assertTrue(first.get("problems").toString().contains("problem: run " + OLDER_25
                + " is from an earlier chat (history only): cite a run of this chat's own step-up"), first.toString());
        Map<String, Object> second = tool.invoke(older);
        assertEquals(true, second.get("accepted"));
        String shown = out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(shown.contains("Problem\n  " + Report.Claim.REMOVED_TEXT), shown);
        assertFalse(shown.contains("520 ms"), shown);
    }

    @Test
    void oneClaimComparesLevelsOfOneTestSessionOnly() throws Exception {
        freshStepUp(OURS_50, OURS_100);
        chatRuns.add(Map.of("runIds", List.of(OTHER_SESSION))); // a second step-up of this chat
        ReportValidator.Result mixed = validator.check(report(claim("The slowest 5% went from 610 ms at 50 users to 1100 ms at 100.",
                ref(OURS_50, "p95Ms", 610), ref(OTHER_SESSION, "p95Ms", 1100))));
        assertEquals(List.of("problem: compares runs from different test sessions (20261127-090000-aaaaaa, "
                + "20261127-091500-cccccc): compare levels only within one step-up"), mixed.messages());

        ReportValidator.Result same = validator.check(report(claim("The slowest 5% went from 610 ms at 50 users to 1137 ms at 100.",
                ref(OURS_50, "p95Ms", 610), ref(OURS_100, "p95Ms", 1137))));
        assertTrue(same.ok(), same.messages().toString());

        validator.setSessionPairs(s -> s.equals(Set.of("20261127-090000-aaaaaa", "20261127-091500-cccccc")));
        assertTrue(validator.check(report(claim("The slowest 5% went from 610 ms at 50 users to 1100 ms at 100.",
                ref(OURS_50, "p95Ms", 610), ref(OTHER_SESSION, "p95Ms", 1100)))).ok(), "an experiment's baseline and experiment");
    }

    @Test
    void numbersOfAnEarlierChatsRunDoNotBackTheReportText() throws Exception {
        freshStepUp(OURS_50, OURS_100);
        ReportValidator.Result r = validator.check(report(claim("At 100 users the slowest 5% take 1137 ms, not 520 ms.",
                ref(OURS_100, "p95Ms", 1137), ref(OLDER_25, "p95Ms", 520))));
        assertTrue(r.messages().contains("problem: numbers not backed by the measurements: 520 ms"), r.messages().toString());
    }

    @Test
    void theVerdictLineUsesThisChatsLatestStepUp() throws Exception {
        freshStepUp(OURS_50, OURS_100);
        assertEquals("Does not meet the target (slowest 5% under 500 ms) at any level tested; at 50 users: 610 ms.",
                validator.verdictLine("POST /checkout"));
    }
}
