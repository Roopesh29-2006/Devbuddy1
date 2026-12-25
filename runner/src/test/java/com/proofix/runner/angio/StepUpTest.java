package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The step-up rules on synthetic results: no load is sent. */
class StepUpTest {

    private static final long MS = 1_000_000L;

    /** A level with {@code requests} requests, {@code errors} of them failed, the given avg and p95. */
    private static StepUp.Level level(int users, long requests, long errors, long avgMs, long p95Ms, boolean cap,
                                      long traced, double dbAvg) {
        LoadGenerator.Result r = new LoadGenerator.Result(0, Duration.ofSeconds(30).toNanos(), requests, requests - errors,
                errors, errors == 0 ? Map.of() : Map.of("500", errors),
                new LatencyStats(requests, avgMs * MS, avgMs * MS, p95Ms * MS, p95Ms * 2 * MS, p95Ms * 2 * MS), requests / 30.0, cap);
        TraceFile.Measure m = new TraceFile.Measure(traced, dbAvg, (long) Math.floor(dbAvg), (long) Math.ceil(dbAvg),
                new LatencyStats(0, 0, 0, 0, 0, 0), 0, 0);
        return new StepUp.Level(users, r, m);
    }

    private static StepUp.Level ok(int users, long avgMs, long p95Ms) {
        return level(users, 10_000, 0, avgMs, p95Ms, false, 200, 53);
    }

    @Test
    void p95MoreThanTwiceTheFirstLevelIsTheBreakingPoint() {
        List<StepUp.Level> ls = List.of(ok(10, 12, 25), ok(25, 14, 40), ok(50, 90, 400), ok(100, 300, 900));
        StepUp.BreakingPoint bp = StepUp.breakingPoint(ls);
        assertEquals(50, bp.users());
        assertEquals(2, bp.index());
        assertEquals("slowest 5% went from 25 ms to 400 ms", bp.reason());
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), ls, bp, null);
        assertEquals("""
                Step-up test on checkout (30 seconds per level):
                  10 users: avg 12 ms, slowest 5% 25 ms, 0 errors
                  25 users: avg 14 ms, slowest 5% 40 ms, 0 errors
                  50 users: avg 90 ms, slowest 5% 400 ms, 0 errors
                  100 users: avg 300 ms, slowest 5% 900 ms, 0 errors
                Breaking point: about 50 users (slowest 5% went from 25 ms to 400 ms). Each checkout made 53 database calls.""",
                text);
    }

    @Test
    void exactlyTwiceIsNotABreakingPoint() {
        assertNull(StepUp.breakingPoint(List.of(ok(10, 80, 100), ok(25, 90, 200))));
        assertEquals(25, StepUp.breakingPoint(List.of(ok(10, 80, 100), ok(25, 90, 201))).users());
    }

    @Test
    void aFastPageThatGetsALittleSlowerGetsANoteNotABreakingPoint() {
        List<StepUp.Level> ls = List.of(ok(1, 14, 16), ok(5, 24, 38), ok(10, 20, 35));
        assertNull(StepUp.breakingPoint(ls));
        assertEquals("Got slower at 5 users (slowest 5% went from 16 ms to 38 ms) but still fast: not a breaking point.",
                StepUp.gotSlower(ls));
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), ls, null, null);
        assertTrue(text.contains("No breaking point found up to 10 users. Got slower at 5 users (slowest 5% went from 16 ms to 38 ms)"), text);
    }

    @Test
    void aFastPageStillBreaksOnErrorsOrWhenItKeepsGettingSlower() {
        assertEquals("errors reached 5% of requests", StepUp.breakingPoint(
                List.of(ok(10, 10, 16), level(25, 1000, 50, 20, 38, false, 20, 53))).reason());
        List<StepUp.Level> ls = List.of(ok(10, 10, 16), ok(25, 20, 38), ok(50, 50, 130));
        assertEquals(50, StepUp.breakingPoint(ls).users());
        assertNull(StepUp.gotSlower(ls), "the breaking point says it already");
    }

    @Test
    void onePercentErrorsIsTheBreakingPointEvenOnTheFirstLevel() {
        StepUp.Level justUnder = level(25, 10_000, 99, 12, 25, false, 200, 53);
        StepUp.Level onePercent = level(50, 10_000, 100, 12, 25, false, 200, 53);
        StepUp.BreakingPoint bp = StepUp.breakingPoint(List.of(ok(10, 12, 25), justUnder, onePercent));
        assertEquals(50, bp.users());
        assertEquals("errors reached 1% of requests", bp.reason());

        StepUp.BreakingPoint first = StepUp.breakingPoint(List.of(level(10, 1000, 15, 12, 25, false, 20, 53), ok(25, 12, 25)));
        assertEquals(10, first.users());
        assertEquals("errors reached 1.5% of requests", first.reason());
    }

    @Test
    void bothReasonsAreNamedWhenBothHold() {
        StepUp.BreakingPoint bp = StepUp.breakingPoint(List.of(ok(10, 12, 25), level(50, 1000, 50, 200, 800, false, 20, 53)));
        assertEquals("slowest 5% went from 25 ms to 800 ms and errors reached 5% of requests", bp.reason());
    }

    @Test
    void noBreakingPointFound() {
        List<StepUp.Level> ls = List.of(ok(10, 9, 12), ok(25, 9, 13), ok(50, 10, 20));
        assertNull(StepUp.breakingPoint(ls));
        assertNull(StepUp.earlyStop(ls, List.of(10, 25, 50)));
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), ls, null, null);
        assertTrue(text.endsWith("No breaking point found up to 50 users. Each checkout made 53 database calls."), text);
    }

    @Test
    void stopsEarlyAboveTwentyPercentErrors() {
        StepUp.Level bad = level(100, 1000, 201, 400, 2000, false, 20, 53);
        List<StepUp.Level> ls = List.of(ok(10, 12, 25), ok(50, 20, 40), bad);
        StepUp.EarlyStop stop = StepUp.earlyStop(ls, List.of(10, 50, 100, 150, 200));
        assertEquals(100, stop.afterUsers());
        assertEquals("more than 20% of requests failed (20.1%)", stop.reason());
        assertEquals(List.of(150, 200), stop.notRun());
        // exactly 20% does not stop
        assertNull(StepUp.earlyStop(List.of(level(10, 1000, 200, 12, 25, false, 20, 53)), List.of(10, 25)));

        String text = StepUp.text("/checkout", Duration.ofSeconds(30), ls, StepUp.breakingPoint(ls), stop);
        assertTrue(text.contains("  100 users: avg 400 ms, slowest 5% 2.0 s, 201 errors (20.1%)\n"), text);
        assertTrue(text.contains("Stopped early after 100 users: more than 20% of requests failed (20.1%). Not run: 150 and 200 users.\n"),
                text);
        assertTrue(text.contains("Breaking point: about 100 users (slowest 5% went from 25 ms to 2.0 s and errors reached 20.1% of requests)."),
                text);
    }

    @Test
    void stopsEarlyAtTheRequestCapAndWhenNothingFinished() {
        StepUp.EarlyStop cap = StepUp.earlyStop(List.of(level(10, 1_000_000, 0, 1, 2, true, 200, 53)), List.of(10, 25, 50));
        assertEquals("it hit the 1000000-request limit", cap.reason());
        assertEquals(List.of(25, 50), cap.notRun());

        List<StepUp.Level> none = List.of(ok(10, 12, 25), level(25, 0, 0, 0, 0, false, 0, 0));
        StepUp.EarlyStop stop = StepUp.earlyStop(none, List.of(10, 25));
        assertEquals("no request finished", stop.reason());
        assertEquals(List.of(), stop.notRun());
        assertEquals(25, StepUp.breakingPoint(none).users());
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), none, StepUp.breakingPoint(none), stop);
        assertTrue(text.contains("  25 users: no request finished\n"), text);
        assertTrue(text.contains("Stopped early after 25 users: no request finished.\n"), text);
    }

    @Test
    void databaseCallsComeFromTheBestTracedLevelAndSayAboutWhenLevelsDisagree() {
        assertEquals("Each checkout made 53 database calls.",
                StepUp.dbCalls("checkout", List.of(ok(10, 1, 2), ok(25, 1, 2))));
        assertEquals("Each checkout made about 53 database calls.", StepUp.dbCalls("checkout",
                List.of(level(10, 100, 0, 1, 2, false, 5, 40), level(25, 100, 0, 1, 2, false, 50, 53))));
        assertEquals("Database calls could not be counted (no traces were recorded).", StepUp.dbCalls("checkout",
                List.of(level(10, 100, 0, 1, 2, false, 0, 0))));
    }

    @Test
    void levelsAreCheckedAgainstTheCaps() throws Exception {
        StepUp.checkLevels(List.of(10, 25, 50, 100, 200));
        StepUp.checkLevels(List.of(1));
        assertThrows(AngioException.class, () -> StepUp.checkLevels(List.of()));
        assertThrows(AngioException.class, () -> StepUp.checkLevels(List.of(0, 10)));
        assertThrows(AngioException.class, () -> StepUp.checkLevels(List.of(10, 201)));
        assertThrows(AngioException.class, () -> StepUp.checkLevels(List.of(25, 10)));
        assertThrows(AngioException.class, () -> StepUp.checkLevels(List.of(10, 10)));
        assertThrows(AngioException.class, () -> StepUp.checkLevels(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)));
    }

    /** {@code answered} requests answered by the app, {@code limited} more by its rate limiter (429). */
    private static StepUp.Level limited(int users, long answered, long errors, long limited, long avgMs, long p95Ms) {
        LoadGenerator.Result r = new LoadGenerator.Result(0, Duration.ofSeconds(30).toNanos(), answered + limited,
                answered - errors, errors, errors == 0 ? Map.of() : Map.of("500", errors),
                new LatencyStats(answered, avgMs * MS, avgMs * MS, p95Ms * MS, p95Ms * 2 * MS, p95Ms * 2 * MS), (answered + limited) / 30.0,
                false, limited, limited == 0 ? Map.of() : Map.of("429", limited));
        return new StepUp.Level(users, r, null);
    }

    @Test
    void rateLimitedAnswersAreNotErrorsAndNotABreakingPoint() {
        // 100 errors among 10,000 answered = 1% (the breaking rule); 90,000 429s must not dilute or add to it
        assertEquals(0.01, limited(50, 10_000, 100, 90_000, 20, 40).errorShare());
        assertEquals(0.0, limited(50, 10_000, 0, 90_000, 20, 40).errorShare());
        List<StepUp.Level> ls = List.of(ok(10, 12, 25), limited(25, 9_000, 0, 5_000, 13, 30), limited(50, 9_000, 0, 60_000, 14, 35));
        assertNull(StepUp.breakingPoint(ls));
        assertNull(StepUp.earlyStop(ls, List.of(10, 25, 50)));
        assertEquals(25, StepUp.rateLimitedFrom(ls));
    }

    @Test
    void aLevelTheLimiterAnsweredEntirelyStopsEarlyButIsNoBreakingPoint() {
        List<StepUp.Level> ls = List.of(ok(10, 12, 25), limited(25, 0, 0, 40_000, 0, 0));
        assertNull(StepUp.breakingPoint(ls));
        StepUp.EarlyStop stop = StepUp.earlyStop(ls, List.of(10, 25, 50));
        assertEquals("every request was rate-limited (the app's limiter is protecting it)", stop.reason());
        assertEquals(List.of(50), stop.notRun());
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), ls, null, stop);
        assertTrue(text.contains("  25 users: every request was rate-limited (40000)\n"), text);
        assertTrue(text.endsWith("The app's rate limiter answered some requests from 25 users on: its protection working, "
                + "not the app breaking. Those answers are not counted as errors or in the times."), text);
    }

    @Test
    void theBaselineIsTheFirstLevelTheAppAnswered() {
        // the first level is all 429s; the p95 rule compares against the 25-user level
        List<StepUp.Level> ls = List.of(limited(10, 0, 0, 500, 0, 0), ok(25, 12, 25), ok(50, 90, 400));
        StepUp.BreakingPoint bp = StepUp.breakingPoint(ls);
        assertEquals(50, bp.users());
        assertEquals("slowest 5% went from 25 ms to 400 ms", bp.reason());
    }

    @Test
    void slownessAmongTheAnsweredRequestsStillBreaks() {
        List<StepUp.Level> ls = List.of(ok(10, 12, 25), limited(25, 5_000, 0, 5_000, 200, 400));
        assertEquals(25, StepUp.breakingPoint(ls).users());
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), ls, StepUp.breakingPoint(ls), null);
        assertTrue(text.contains("  25 users: avg 200 ms, slowest 5% 400 ms, 0 errors, 5000 rate-limited\n"), text);
    }

    @Test
    void withoutRateLimitsTheTextIsUnchanged() {
        String text = StepUp.text("/checkout", Duration.ofSeconds(30), List.of(ok(10, 12, 25)), null, null);
        assertTrue(!text.contains("rate"), text);
    }

    @Test
    void theWholeRunMustFitInThirtyMinutes() throws Exception {
        StepUp.checkTotal(5, Duration.ofMinutes(5), Duration.ofMinutes(5));
        AngioException e = assertThrows(AngioException.class,
                () -> StepUp.checkTotal(6, Duration.ofMinutes(5), Duration.ofSeconds(1)));
        assertTrue(e.getMessage().contains("at most 30 minutes"), e.getMessage());
    }
}
