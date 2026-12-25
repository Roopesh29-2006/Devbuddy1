package com.proofix.agent.findings;

import com.proofix.agent.FakeClock;
import com.proofix.agent.ScriptedExecutor;
import com.proofix.agent.TestMap;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.ReadTools;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.tools.NeutralWordsTestAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pattern detection: each finding at, just below and just above its threshold, its role and its
 * text; the real numbers of 26 Nov (53 calls per checkout, 89.7% waiting for a connection); the
 * findings in run_hotspots and run_stepup results.
 */
class FindingsTest {

    @TempDir
    Path tmp;

    static final String RUN = "r1";

    // --- synthetic answers (the shape of RunQueries.hotspots) ---------------------------------

    static Map<String, Object> answer(double unmatched, Map<?, ?>... hot) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", RUN);
        run.put("tracedRequests", 200L);
        run.put("unmatchedShare", unmatched);
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("endpoint", "POST /checkout");
        a.put("run", run);
        a.put("hotspots", List.of(hot));
        return a;
    }

    static Map<String, Object> db(double calls, double selfMs) {
        return Map.of("label", "Datastore", "key", TestMap.POSTGRES, "kind", "POSTGRESQL", "callsPerRequest", calls,
                "selfMsPerRequest", selfMs, "selfShare", 0.1);
    }

    static Map<String, Object> step(String cls, String name, double calls, double totalMs, boolean usesDb) {
        return Map.of("label", "Method", "key", "Method:" + cls + "." + name + "()", "class", cls, "name", name,
                "callsPerRequest", calls, "totalMsPerRequest", totalMs, "selfShare", 0.05,
                "uses", usesDb ? List.of(Map.of("kind", "POSTGRESQL", "observedInRun", true)) : List.of());
    }

    static Map<String, Object> pool(double share) {
        return Map.of("label", "ConnectionPool", "key", TestMap.POOL, "callsPerRequest", 1.0, "totalMsPerRequest", 690.0,
                "selfShare", share);
    }

    static List<String> kinds(Map<String, Object> answer) {
        return Findings.from(answer).stream().map(Finding::kind).toList();
    }

    // --- MANY_DB_CALLS ----------------------------------------------------------------------

    @Test
    void manyDatabaseCallsAboveTen() {
        assertEquals(List.of(), kinds(answer(0, db(9, 5))));
        assertEquals(List.of(), kinds(answer(0, db(10, 5))), "at the threshold: not more than 10");
        assertEquals(List.of(Findings.MANY_DB_CALLS), kinds(answer(0, db(10.5, 5))));
        assertEquals(List.of(Findings.MANY_DB_CALLS), kinds(answer(0, db(11, 5))));
    }

    @Test
    void manyDatabaseCallsNamesTheBusiestStepAndIsAPossibleCause() {
        Finding f = Findings.from(answer(0, db(52.6, 77), step("shop.CartItemRepository", "findById", 50, 70, true))).get(0);
        assertEquals(Finding.POSSIBLE_CAUSE, f.role());
        assertEquals("About 53 database calls per checkout - possible N+1 pattern (one database call per record). Most come from "
                + "CartItemRepository.findById (50 per checkout).", f.text());
        assertEquals(List.of(new Finding.Evidence(RUN, "callsPerRequest", TestMap.POSTGRES),
                new Finding.Evidence(RUN, "callsPerRequest", "Method:shop.CartItemRepository.findById()")), f.evidence());
        assertEquals(Map.of("callsPerRequest", 52.6, "stepCallsPerRequest", 50.0), f.numbers());
    }

    @Test
    void withoutASingleBusyStepOnlyTheCountIsGiven() {
        Finding f = Findings.from(answer(0, db(20, 10), step("shop.Cart", "load", 1, 5, true))).get(0);
        assertEquals("About 20 database calls per checkout - possible N+1 pattern (one database call per record).", f.text());
        Finding g = Findings.from(answer(0, db(40, 10), step("shop.Cart", "load", 12, 5, true))).get(0);
        assertTrue(g.text().endsWith(" The step making the most is Cart.load (12 per checkout)."), g.text());
    }

    // --- POOL_WAIT --------------------------------------------------------------------------

    @Test
    void waitingForAConnectionAboveThirtyPercentIsASymptom() {
        assertEquals(List.of(), kinds(answer(0, pool(0.29))));
        assertEquals(List.of(), kinds(answer(0, pool(0.30))), "at the threshold");
        assertEquals(List.of(Findings.POOL_WAIT), kinds(answer(0, pool(0.31))));
        Finding f = Findings.from(answer(0, pool(0.897))).get(0);
        assertEquals(Finding.SYMPTOM, f.role());
        assertEquals("Requests wait for a free database connection (89.7% of time). This shows the line is full, not why - "
                + "check how long each request holds a connection.", f.text());
        assertEquals(List.of(new Finding.Evidence(RUN, "selfShare", TestMap.POOL)), f.evidence());
    }

    // --- SLOW_DB_STEP -----------------------------------------------------------------------

    @Test
    void aSlowDatabaseStepHasFewCallsAndMoreThanAHundredMsEach() {
        assertEquals(List.of(Findings.SLOW_DB_STEP), kinds(answer(0, step("shop.Report", "build", 1, 240, true))));
        assertEquals(List.of(Findings.SLOW_DB_STEP), kinds(answer(0, step("shop.Report", "build", 3, 303, true))), "3 calls: at the limit");
        assertEquals(List.of(), kinds(answer(0, step("shop.Report", "build", 3.5, 400, true))), "more than 3 calls");
        assertEquals(List.of(), kinds(answer(0, step("shop.Report", "build", 1, 100, true))), "100 ms per call: not more");
        assertEquals(List.of(), kinds(answer(0, step("shop.Report", "build", 1, 99, true))));
        assertEquals(List.of(Findings.SLOW_DB_STEP), kinds(answer(0, step("shop.Report", "build", 1, 101, true))));
        assertEquals(List.of(), kinds(answer(0, step("shop.Report", "build", 1, 240, false))), "a step that uses no database");
        assertEquals(List.of(), kinds(answer(0, step("shop.Report", "build", 0, 240, true))), "no calls");
    }

    @Test
    void aSlowDatabaseStepTextAndRole() {
        Finding f = Findings.from(answer(0, step("shop.Report", "build", 1, 240, true))).get(0);
        assertEquals(Finding.POSSIBLE_CAUSE, f.role());
        assertEquals("Report.build takes about 240 ms per call (1 call per checkout) - possible slow database step.", f.text());
        assertEquals(240.0, f.numbers().get("msPerCall"));
        Finding d = Findings.from(answer(0, db(2, 300))).get(0);
        assertEquals("Postgres calls take about 150 ms per call (2 calls per checkout) - possible slow database step.", d.text());
    }

    /** Found by the benchmark: a Python page busy with a calculation, whose one query seemed to take 109 ms. */
    @Test
    void aQueryThatIsFastWithFewerUsersIsNotTheCause() {
        List<Finding> found = Findings.from(answer(0, db(1, 109)));
        Finding f = Findings.checkedWithFewerUsers(found, 5, answer(0, db(1, 3)), 1).get(0);
        assertEquals(Findings.DB_SLOWER_UNDER_LOAD, f.kind());
        assertEquals(Finding.SYMPTOM, f.role());
        assertTrue(f.text().startsWith("Database calls take about 109 ms each with 5 users, but only 3 ms with 1, so the query itself isn't slow."), f.text());
        assertEquals(found, Findings.checkedWithFewerUsers(found, 5, answer(0, db(1, 60)), 1), "already slow with 1 user");
        assertEquals(found, Findings.checkedWithFewerUsers(found, 5, answer(0), 1), "not measured with 1 user");
    }

    // --- UNEXPLAINED_TIME -------------------------------------------------------------------

    @Test
    void unexplainedTimeAboveTwentyPercentIsALimit() {
        assertEquals(List.of(), kinds(answer(0.19)));
        assertEquals(List.of(), kinds(answer(0.20)), "at the threshold");
        assertEquals(List.of(Findings.UNEXPLAINED_TIME), kinds(answer(0.21)));
        Finding f = Findings.from(answer(0.234)).get(0);
        assertEquals(Finding.LIMIT, f.role());
        assertEquals("DevBuddy can't see where 23.4% of the time goes.", f.text());
        assertEquals(List.of(new Finding.Evidence(RUN, "unmatchedShare", null)), f.evidence());
    }

    // --- together -----------------------------------------------------------------------------

    @Test
    void causesComeBeforeSymptomsAndLimitsAndAnUntracedRunHasNone() {
        assertEquals(List.of(Findings.MANY_DB_CALLS, Findings.POOL_WAIT, Findings.UNEXPLAINED_TIME),
                kinds(answer(0.25, pool(0.897), db(52.6, 77))));
        Map<String, Object> untraced = answer(0.5, pool(0.9), db(60, 5));
        ((Map<String, Object>) untraced.get("run")).put("tracedRequests", 0L);
        assertEquals(List.of(), kinds(untraced));
    }

    @Test
    void findingTextsUseNeutralWords() {
        List<String> bad = new ArrayList<>();
        for (Finding f : Findings.from(answer(0.25, pool(0.9), db(52.6, 77), db(2, 300), step("shop.Cart", "load", 50, 70, true),
                step("shop.Report", "build", 1, 240, true)))) {
            bad.addAll(NeutralWordsTestAccess.offenders(f.text()));
        }
        assertEquals(List.of(), bad);
    }

    // --- in the tools -------------------------------------------------------------------------

    @Test
    void runHotspotsReturnsTheFindingsOfTheRealNightNumbers() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        TestMap.addRun(graph, TestMap.nightRun("20261126-201500-abcdef-users-100", 100, 769, 1137));
        AgentTool hotspots = ReadTools.all(graph).get(3);
        Map<String, Object> r = hotspots.invoke(Map.of("runId", "20261126-201500-abcdef-users-100"));
        List<?> findings = (List<?>) r.get("findings");
        assertEquals(List.of("MANY_DB_CALLS", "POOL_WAIT"), findings.stream().map(f -> ((Map<?, ?>) f).get("kind")).toList(), r.toString());
        assertEquals(List.of("possible cause", "symptom"), findings.stream().map(f -> ((Map<?, ?>) f).get("role")).toList());
        assertTrue(((Map<?, ?>) findings.get(0)).get("text").toString().startsWith("About 53 database calls per checkout"));
        assertTrue(((Map<?, ?>) findings.get(1)).get("text").toString().contains("(89.7% of time)"));
    }

    @Test
    void runStepupAttachesTheFindingsOfTheHighestTracedLevel() throws Exception {
        Path graph = TestMap.write(tmp.resolve("map.rl"));
        FakeClock clock = new FakeClock();
        ScriptedExecutor executor = new ScriptedExecutor(clock, u -> ScriptedExecutor.result(1000L * u, 0, 0, u * 7L, u * 11L));
        executor.onLevel = (users, id) -> {
            if (users == 100) return; // the highest level is not on the map: the one below counts
            try {
                TestMap.addRun(graph, TestMap.nightRun(id, users, users * 7.0, users * 11.0));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        StepUpTool tool = new StepUpTool(graph, "http://127.0.0.1:8080", null, new Budget(clock), p -> true, executor,
                new PrintStream(OutputStream.nullOutputStream()));
        Map<String, Object> r = tool.invoke(Map.of("page", "POST /checkout", "levels", List.of(10, 50, 100), "secondsPerLevel", 20));
        assertEquals(true, r.get("ran"), r.toString());
        assertEquals("20261126-201501-abcdef-users-050", r.get("findingsFromRunId"));
        List<?> findings = (List<?>) r.get("findings");
        assertEquals(List.of("MANY_DB_CALLS", "POOL_WAIT"), findings.stream().map(f -> ((Map<?, ?>) f).get("kind")).toList());
    }
}
