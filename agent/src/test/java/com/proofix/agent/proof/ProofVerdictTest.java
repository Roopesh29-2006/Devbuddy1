package com.proofix.agent.proof;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The proof's verdict, one test per result, computed in code. */
class ProofVerdictTest {

    static final Duration LIMIT = Duration.ofSeconds(600);
    static final AnswerCheck.Diff SAME = new AnswerCheck.Diff(true, "same status and fields", List.of(), List.of());

    static Map<String, Object> level(int users, double p95, long errors, String run) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("users", users);
        m.put("requests", 1000);
        m.put("p95Ms", p95);
        m.put("errors", errors);
        m.put("errorShare", errors / 1000.0);
        m.put("rateLimited", 0);
        m.put("runId", run);
        return m;
    }

    static List<Map<String, Object>> run(String id, double... p95) {
        int[] users = {10, 25, 50, 100};
        List<Map<String, Object>> l = new ArrayList<>();
        for (int i = 0; i < p95.length; i++) l.add(level(users[i], p95[i], 0, id + "-users-" + String.format("%03d", users[i])));
        return l;
    }

    static TestCommand.Result tests(Map<String, JUnitReports.Status> t) {
        return new TestCommand.Result(true, false, 0, t, Duration.ofSeconds(37), null);
    }

    static final Map<String, JUnitReports.Status> FOUR = Map.of("a.ATest#one", JUnitReports.Status.PASSED, "a.ATest#two",
            JUnitReports.Status.PASSED, "a.ATest#three", JUnitReports.Status.PASSED, "a.ATest#four", JUnitReports.Status.PASSED);

    static ProofVerdict.Result decide(List<Map<String, Object>> before, List<Map<String, Object>> after, TestCommand.Result tb,
                                      TestCommand.Result ta, AnswerCheck.Diff answers) {
        return ProofVerdict.decide(new ProofVerdict.Input("branch fix/faster", "POST /orders", 500, before, after, tb, ta, LIMIT, answers));
    }

    @Test
    void proven() {
        ProofVerdict.Result r = decide(run("b", 100, 200, 500, 957), run("a", 50, 80, 120, 212), tests(FOUR), tests(FOUR), SAME);
        assertEquals(ProofVerdict.Kind.PROVEN, r.kind());
        assertEquals("Proof (DevBuddy) - branch fix/faster: PROVEN", r.headline());
        assertEquals(List.of("Slowest 5% at 100 users: 957 -> 212 ms (-78%), within your 500 ms target.",
                "Your tests: 4 passed before, 4 passed after.", "POST /orders answers: same status and fields",
                "Runs: before b-users-100, after a-users-100"), r.lines());
        assertEquals(100, r.users());
    }

    @Test
    void improvedButAboveTheTarget() {
        ProofVerdict.Result r = decide(run("b", 957), run("a", 669), tests(FOUR), tests(FOUR), SAME);
        assertEquals(ProofVerdict.Kind.IMPROVED, r.kind());
        assertEquals("Slowest 5% at 10 users: 957 -> 669 ms (-30%), above your 500 ms target.", r.lines().get(0));
    }

    @Test
    void targetMetButTestsNotRunIsImproved() {
        ProofVerdict.Result r = decide(run("b", 957), run("a", 212), null, null, SAME);
        assertEquals(ProofVerdict.Kind.IMPROVED, r.kind());
        assertEquals("Slowest 5% at 10 users: 957 -> 212 ms (-78%), within your 500 ms target. Tests not run, so not proven.",
                r.lines().get(0));
        assertEquals("Tests not run: no --test-cmd", r.lines().get(1));
    }

    @Test
    void noRealChange() {
        ProofVerdict.Result r = decide(run("b", 883), run("a", 790), tests(FOUR), tests(FOUR), SAME);
        assertEquals(ProofVerdict.Kind.NO_REAL_CHANGE, r.kind(), "-11% is within the noise of same-code runs");
        assertEquals(ProofVerdict.Kind.NO_REAL_CHANGE, decide(run("b", 500), run("a", 590), null, null, SAME).kind());
    }

    @Test
    void worse() {
        assertEquals(ProofVerdict.Kind.WORSE, decide(run("b", 500), run("a", 600), tests(FOUR), tests(FOUR), SAME).kind());
    }

    @Test
    void aMissingTestAfterBrokeSomething() {
        Map<String, JUnitReports.Status> after = new java.util.TreeMap<>(FOUR);
        after.remove("a.ATest#two");
        after.put("a.ATest#three", JUnitReports.Status.FAILED);
        ProofVerdict.Result r = decide(run("b", 957), run("a", 212), tests(FOUR), tests(after), SAME);
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertEquals("What broke: 2 tests that passed before do not pass after: a.ATest#three (fails), a.ATest#two (missing).",
                r.lines().get(0));
        assertEquals("Your tests: 4 passed before, 2 passed, 1 failed after.", r.lines().get(2));
    }

    @Test
    void changedAnswersBrokeSomething() {
        AnswerCheck.Answers b = new AnswerCheck.Answers(new TreeSet<>(List.of("2xx")), new TreeSet<>(List.of("orderId", "total")), true, 0);
        AnswerCheck.Answers a = new AnswerCheck.Answers(new TreeSet<>(List.of("2xx")), new TreeSet<>(List.of("orderId")), true, 0);
        ProofVerdict.Result r = decide(run("b", 957), run("a", 212), tests(FOUR), tests(FOUR), AnswerCheck.compare(b, a));
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertEquals("What broke: POST /orders answers changed: missing fields: total.", r.lines().get(0));
        assertEquals("POST /orders answers: changed: missing fields: total", r.lines().get(3));
    }

    @Test
    void errorsWhereBeforeHadNoneBrokeSomethingWithTheCount() {
        List<Map<String, Object>> after = run("a", 50, 212);
        after.set(1, level(25, 212, 7, "a-users-025"));
        ProofVerdict.Result r = decide(run("b", 100, 957), after, tests(FOUR), tests(FOUR), SAME);
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertTrue(r.lines().get(0).contains("after had 7 errors at 25 users, where before had none"), r.lines().get(0));
    }

    @Test
    void withoutReportsTheExitCodeCounts() {
        TestCommand.Result ok = new TestCommand.Result(true, false, 0, null, Duration.ofSeconds(5), null);
        TestCommand.Result bad = new TestCommand.Result(true, false, 1, null, Duration.ofSeconds(5), null);
        ProofVerdict.Result r = decide(run("b", 957), run("a", 212), ok, bad, SAME);
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertTrue(r.broke().get(0).equals("your tests passed before and fail after (exit code 1)"), r.broke().toString());
        assertEquals(ProofVerdict.Kind.PROVEN, decide(run("b", 957), run("a", 212), ok, ok, SAME).kind());
        TestCommand.Result late = new TestCommand.Result(true, true, null, null, LIMIT, null);
        assertEquals("your tests did not finish in 600 s after the change",
                decide(run("b", 957), run("a", 212), ok, late, SAME).broke().get(0));
    }

    @Test
    void comparedAtTheHighestLevelBothReached() {
        ProofVerdict.Result r = decide(run("b", 100, 900), run("a", 60, 200, 300, 400), tests(FOUR), tests(FOUR), SAME);
        assertEquals(25, r.users());
        assertEquals(ProofVerdict.Kind.PROVEN, r.kind());
        assertEquals(ProofVerdict.Kind.NOT_COMPARED, decide(run("b"), run("a", 100), null, null, SAME).kind());
    }

    @Test
    void failedAnswersShowNoSpeed() {
        AnswerCheck.Answers b = new AnswerCheck.Answers(new TreeSet<>(List.of("2xx")), new TreeSet<>(List.of("orderId", "total")), true, 0);
        AnswerCheck.Answers a = new AnswerCheck.Answers(new TreeSet<>(List.of("4xx")), new TreeSet<>(), true, 0);
        ProofVerdict.Result r = decide(run("b", 916), run("a", 145), tests(FOUR), tests(FOUR), AnswerCheck.compare(b, a));
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertEquals("Speed not compared: after's answers changed (status 2xx -> 4xx; missing fields: orderId, total).",
                r.lines().get(1));
        assertTrue(r.lines().stream().noneMatch(l -> l.contains("within your") || l.contains("145")), r.lines().toString());
        assertEquals(null, r.beforeP95());
        assertEquals(null, r.afterP95());
        assertTrue(r.toJson().get("afterP95Ms") == null);
        assertEquals("Runs: before b-users-010, after a-users-010", r.lines().get(4), "the runs are still named");
    }

    @Test
    void newErrorsShowNoSpeedWithTheirSplit() {
        List<Map<String, Object>> after = run("a", 145);
        Map<String, Object> l = level(10, 145, 250, "a-users-010");
        l.put("errorsByClass", Map.of("4xx", 250L));
        after.set(0, l);
        ProofVerdict.Result r = decide(run("b", 916), after, tests(FOUR), tests(FOUR), SAME);
        assertEquals("Speed not compared: after had errors (4xx 250) where before had none.", r.lines().get(1));
    }

    @Test
    void aFailingTestAloneStillShowsTheSpeed() {
        Map<String, JUnitReports.Status> after = new java.util.TreeMap<>(FOUR);
        after.put("a.ATest#one", JUnitReports.Status.FAILED);
        ProofVerdict.Result r = decide(run("b", 957), run("a", 212), tests(FOUR), tests(after), SAME);
        assertEquals(ProofVerdict.Kind.BROKE_SOMETHING, r.kind());
        assertTrue(r.lines().get(1).startsWith("Slowest 5% at 10 users: 957 -> 212 ms"), r.lines().toString());
    }

    @Test
    void theDatabaseCallsAreShownOnlyWhenBothWereCounted() {
        Map<String, Object> was = level(25, 134, 0, "b-users-025");
        Map<String, Object> now = level(25, 119, 0, "a-users-025");
        assertFalse(callLine(was, now).contains("Database calls"));
        was.put("dbCallsPerRequest", 13.0);
        assertFalse(callLine(was, now).contains("Database calls"));
        now.put("dbCallsPerRequest", 4.0);
        assertTrue(callLine(was, now).contains("Database calls per request: 13 -> 4."));
    }

    private static String callLine(Map<String, Object> was, Map<String, Object> now) {
        return String.join("\n", ProofVerdict.decide(new ProofVerdict.Input("branch fix/x", "GET /owners", 1000, List.of(was), List.of(now),
                null, null, java.time.Duration.ZERO, null, null)).lines());
    }
}
