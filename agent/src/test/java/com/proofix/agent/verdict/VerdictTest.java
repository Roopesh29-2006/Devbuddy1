package com.proofix.agent.verdict;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The code's verdict against the response-time target: per level, up to which load, and the line. */
class VerdictTest {

    static Map<String, Object> level(int users, double p95, double errorShare) {
        return Map.of("users", users, "requests", 1000, "p95Ms", p95, "errorShare", errorShare, "rateLimited", 0);
    }

    /** Last night's shape: fine at 10, 25 and 50 users, 1137 ms at 100. */
    static final List<Map<String, Object>> NIGHT = List.of(level(10, 120, 0), level(25, 260, 0), level(50, 610, 0),
            level(100, 1137, 0));

    @Test
    void theDefaultTargetIsSlowestFivePercentUnderOneSecond() {
        Target t = new Target();
        assertEquals(1000, t.p95Ms());
        assertEquals(Target.Source.DEFAULT, t.source());
        assertEquals("slowest 5% under 1000 ms", t.describe());
        assertEquals("Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100 (1137 ms).",
                Verdict.line(NIGHT, t.p95Ms()));
        assertEquals(50, Verdict.upToUsers(NIGHT, 1000));
        assertTrue(Verdict.missed(NIGHT, 1000));
    }

    @Test
    void aLowerTargetChangesTheVerdict() {
        assertEquals("Meets the target (slowest 5% under 500 ms) up to 25 users; not at 50 (610 ms).", Verdict.line(NIGHT, 500));
        assertEquals("Meets the target (slowest 5% under 2000 ms) at every level tested, up to 100 users.", Verdict.line(NIGHT, 2000));
        assertFalse(Verdict.missed(NIGHT, 2000));
    }

    @Test
    void whenEveryLevelMissesTheTarget() {
        assertEquals("Does not meet the target (slowest 5% under 100 ms) at any level tested; at 10 users: 120 ms.",
                Verdict.line(NIGHT, 100));
        assertNull(Verdict.upToUsers(NIGHT, 100));
    }

    @Test
    void upToCountsFromTheLowestLevelAndStopsAtTheFirstMiss() {
        List<Map<String, Object>> noisy = List.of(level(10, 1200, 0), level(25, 300, 0), level(50, 400, 0));
        assertNull(Verdict.upToUsers(noisy, 1000), "not 50: the first level already missed");
        assertEquals("Does not meet the target (slowest 5% under 1000 ms) at the lowest level tested: 10 users (1200 ms).",
                Verdict.line(noisy, 1000));
    }

    @Test
    void theP95MustBeUnderTheTargetNotEqual() {
        assertEquals(false, Verdict.meets(level(10, 1000, 0), 1000));
        assertEquals(true, Verdict.meets(level(10, 999.9, 0), 1000));
    }

    @Test
    void errorsCountAgainstALevelButNeverDecideAlone() {
        assertEquals(false, Verdict.meets(level(50, 300, 0.032), 1000), "fast but 3.2% errors");
        assertEquals(true, Verdict.meets(level(50, 300, 0.009), 1000));
        assertEquals(false, Verdict.meets(level(100, 1137, 0), 1000), "no errors, but too slow: not 'handles it'");
        assertEquals("Meets the target (slowest 5% under 1000 ms) up to 25 users; not at 50 (300 ms, 3.2% errors).",
                Verdict.line(List.of(level(10, 100, 0), level(25, 200, 0), level(50, 300, 0.032)), 1000));
    }

    @Test
    void aFullyRateLimitedLevelIsNotMeasurable() {
        Map<String, Object> limited = Map.of("users", 100, "requests", 800, "p95Ms", 3.0, "errorShare", 0.0, "rateLimited", 800);
        assertNull(Verdict.meets(limited, 1000));
        assertEquals("Meets the target (slowest 5% under 1000 ms) up to 50 users; not at 100 (not measurable: every request "
                + "was rate-limited).", Verdict.line(List.of(level(50, 400, 0), limited), 1000));
        assertNull(Verdict.meets(Map.of("users", 1, "requests", 0), 1000), "no answers at all");
    }

    @Test
    void annotateAddsMeetsTargetToEveryLevel() {
        List<Map<String, Object>> a = Verdict.annotate(NIGHT, 1000);
        assertEquals(List.of(true, true, true, false), a.stream().map(m -> m.get("meetsTarget")).toList());
        assertEquals(1137.0, a.get(3).get("p95Ms"));
    }

    @Test
    void withoutAStepUpThereIsNoVerdict() {
        assertEquals("No verdict against the target (slowest 5% under 1000 ms): no step-up test of POST /checkout ran in this chat.",
                new StepUps().verdict("POST /checkout", 1000));
    }

    @Test
    void theTargetHasBounds() {
        assertNull(Target.check(50));
        assertNull(Target.check(60_000));
        assertEquals("the target must be between 50 and 60000 ms", Target.check(49));
        assertEquals("the target must be between 50 and 60000 ms", Target.check(60_001));
        assertThrows(IllegalArgumentException.class, () -> new Target(49, Target.Source.OPTION));
        assertThrows(IllegalArgumentException.class, () -> new Target().set(60_001, Target.Source.CHAT));
    }

    @Test
    void setTargetRefusesOutOfBoundsAndRecomputesVerdicts() {
        Target t = new Target();
        StepUps s = new StepUps();
        s.add(Map.of("ran", true, "page", "POST /checkout", "levels", NIGHT));
        int[] saved = {0};
        SetTargetTool tool = new SetTargetTool(t, s, p -> saved[0] = p);
        assertEquals("the target must be between 50 and 60000 ms", tool.invoke(Map.of("p95Ms", 10)).get("error"));
        assertEquals(1000, t.p95Ms());
        Map<String, Object> r = tool.invoke(Map.of("p95Ms", 500));
        assertEquals(500, t.p95Ms());
        assertEquals(Target.Source.CHAT, t.source());
        assertEquals(500, saved[0]);
        assertEquals(Map.of("POST /checkout", "Meets the target (slowest 5% under 500 ms) up to 25 users; not at 50 (610 ms)."),
                r.get("verdicts"));
    }
}
