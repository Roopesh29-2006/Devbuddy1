package com.proofix.agent.experiment;

import com.proofix.agent.BookingsMap;
import com.proofix.agent.TestMap;
import com.proofix.agent.experiment.Comparison.Kind;
import com.proofix.agent.experiment.Comparison.Metrics;
import com.proofix.runner.graph.store.RunQueries;
import com.proofix.runner.graph.store.RunStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The classification of a setting experiment, with its exact thresholds, and the summary line. */
class ComparisonTest {

    @TempDir
    Path tmp;

    static final String POOL = "database connection pool size";

    /** avg, wait (ms and share), db ms; traced, no errors (the slowest 5% does not decide the class). */
    static Metrics m(double avg, double wait, double share, double db) {
        return new Metrics(50, "r", avg, avg * 2, wait, share, db, 0, true);
    }

    /** One level at {@code users}: avg, p95, wait (ms, share), db ms; traced, no errors. */
    static Metrics at(int users, double avg, double p95, double wait, double share, double db) {
        return new Metrics(users, "r", avg, p95, wait, share, db, 0, true);
    }

    static final Comparison.Change POOL_50 = new Comparison.Change("pool", 50, 10, 500);

    static Kind kind(Metrics b, Metrics e) {
        return Comparison.classify(b, e).kind();
    }

    @Test
    void theRealPoolExperimentOf25NovemberIsQueueMoved() {
        assertEquals(Kind.QUEUE_MOVED, kind(m(420, 333, 0.8, 77), m(213, 0, 0, 202)));
    }

    @Test
    void queueMovedTellsBothSidesWithThe27NovemberNumbers() {
        Metrics before = at(100, 802.4, 882.8, 497.5, 0.62, 75.3);
        Metrics after = at(100, 439.1, 669.2, 0, 0, 210.4);
        assertEquals(Kind.QUEUE_MOVED, kind(before, after));
        assertEquals("A bigger pool (50 instead of 10) improved the slowest 5% at 100 users from 883 to 669 ms, still above your 500 ms "
                + "target. Database time per request rose from 75 to 210 ms and the connection wait fell from 62% to 0% of the time, "
                + "so the wait moved into the database. More connections do not remove the work per request.",
                Comparison.summary(Comparison.classify(before, after), before, after, POOL_50));
    }

    @Test
    void capacityTellsBothSides() {
        Metrics before = at(50, 500, 900, 300, 0.6, 100);
        Metrics after = at(50, 250, 420, 20, 0.08, 103);
        assertEquals(Kind.CAPACITY, kind(before, after));
        assertEquals("A bigger pool (40 instead of 10) improved the slowest 5% at 50 users from 900 to 420 ms, now within your 500 ms "
                + "target. Database time per request stayed near 100 ms (103 ms after) and the connection wait fell from 60% to 8% of "
                + "the time, so requests were waiting for too few connections.",
                Comparison.summary(Comparison.classify(before, after), before, after, new Comparison.Change("pool", 40, 10, 500)));
    }

    @Test
    void inconclusiveTellsBothSidesToo() {
        Metrics before = at(100, 802.4, 882.8, 497.5, 0.62, 75.3);
        Metrics errors = new Metrics(100, "r", 439.1, 669.2, 0, 0, 210.4, 0.02, true);
        assertEquals("Inconclusive: errors at 100 users in the experiment (2%). A bigger pool (50 instead of 10) changed the slowest 5% "
                + "at 100 users from 883 to 669 ms (still above your 500 ms target); database time per request 75 to 210 ms; connection "
                + "wait 62% to 0% of the time.", Comparison.summary(Comparison.classify(before, errors), before, errors, POOL_50));
    }

    @Test
    void aWorseOrUnchangedSlowestFivePercentIsSaidAsItIs() {
        Metrics before = at(50, 300, 400, 30, 0.05, 100);
        assertTrue(Comparison.summary(Comparison.classify(before, at(50, 330, 520, 30, 0.05, 100)), before,
                at(50, 330, 520, 30, 0.05, 100), POOL_50).contains("made the slowest 5% at 50 users worse, from 400 to 520 ms, now "
                + "above your 500 ms target."));
        assertTrue(Comparison.summary(Comparison.classify(before, at(50, 300, 410, 30, 0.05, 100)), before,
                at(50, 300, 410, 30, 0.05, 100), POOL_50).contains("barely changed the slowest 5% at 50 users (400 to 410 ms), within your "
                + "500 ms target."));
    }

    @Test
    void theWaitDropThreshold() {
        Metrics before = m(100, 100, 0.5, 100);
        assertEquals(Kind.QUEUE_MOVED, kind(before, m(100, 50, 0.3, 150)), "a drop of exactly 50% counts");
        assertEquals(Kind.NO_EFFECT, kind(before, m(100, 50.1, 0.3, 150)), "just under 50%");
        assertEquals(Kind.QUEUE_MOVED, kind(before, m(100, 10, 0.1, 150)), "above");
    }

    @Test
    void theDatabaseRiseThreshold() {
        Metrics before = m(100, 100, 0.5, 100);
        assertEquals(Kind.QUEUE_MOVED, kind(before, m(70, 0, 0, 125)), "a rise of exactly 25% is QUEUE_MOVED");
        assertEquals(Kind.CAPACITY, kind(before, m(70, 0, 0, 124.9)), "just under 25%, total down 30%: CAPACITY");
        assertEquals(Kind.QUEUE_MOVED, kind(before, m(70, 0, 0, 200)), "above");
    }

    @Test
    void theTotalDropThreshold() {
        Metrics before = m(100, 100, 0.5, 100);
        assertEquals(Kind.CAPACITY, kind(before, m(80, 0, 0, 100)), "a drop of exactly 20% counts");
        Comparison.Verdict under = Comparison.classify(before, m(80.1, 0, 0, 100));
        assertEquals(Kind.INCONCLUSIVE, under.kind(), "just under 20%");
        assertEquals("the wait fell but the average time did not drop by 20%", under.reason());
        assertEquals(Kind.CAPACITY, kind(before, m(50, 0, 0, 100)), "above");
    }

    @Test
    void theMinimumWaitShare() {
        assertEquals(Kind.NO_EFFECT, kind(m(100, 9.99, 0.0999, 50), m(50, 0, 0, 100)), "under 10% of the time already");
        assertEquals(Kind.QUEUE_MOVED, kind(m(100, 10, 0.10, 50), m(50, 0, 0, 100)), "exactly 10% is a real wait");
        assertEquals(Kind.NO_EFFECT, kind(m(100, 0, 0, 50), m(100, 0, 0, 50)), "no pool wait measured at all");
    }

    @Test
    void errorsOrMissingTracesAreInconclusive() {
        Metrics b = m(420, 333, 0.8, 77);
        Metrics errors = new Metrics(50, "r", 213, 426, 0, 0, 202, 0.01, true);
        assertEquals(new Comparison.Verdict(Kind.INCONCLUSIVE, "errors at 50 users in the experiment (1%)"), Comparison.classify(b, errors));
        Metrics fewErrors = new Metrics(50, "r", 213, 426, 0, 0, 202, 0.0099, true);
        assertEquals(Kind.QUEUE_MOVED, kind(b, fewErrors), "just under 1%");
        Metrics untraced = new Metrics(50, "r", 213, 0, 0, 0, 0, 0, false);
        assertEquals(new Comparison.Verdict(Kind.INCONCLUSIVE, "no traced data at 50 users in the experiment"), Comparison.classify(b, untraced));
        assertEquals("Inconclusive: no traced data at 50 users in the experiment. A bigger pool (50 instead of 10) changed the slowest 5% "
                + "at 50 users from 840 to 0 ms (now within your 500 ms target); database time and connection wait were not traced.",
                Comparison.summary(Comparison.classify(b, untraced), b, untraced, POOL_50));
    }

    @Test
    void fromTheRunsOnTheMapAtTheHighestLevelBothReached() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        String base50 = "20261127-090000-aaaaaa-users-050";
        String exp25 = "20261127-091000-bbbbbb-users-025";
        String exp50 = "20261127-091000-bbbbbb-users-050";
        TestMap.addRun(graph, TestMap.freshLevel(base50, 50)); // avg 420, wait 333 (80%), database 77
        TestMap.addRun(graph, experimentRun(exp25, 25, 150, 0, 120));
        TestMap.addRun(graph, experimentRun(exp50, 50, 213, 0, 202));
        List<Map<String, Object>> baseline = List.of(level(25, null, 300), level(50, base50, 420));
        List<Map<String, Object>> experiment = List.of(level(25, exp25, 150), level(50, exp50, 213));
        Comparison.Result r = Comparison.compare(baseline, experiment, id -> hotspots(graph, id), POOL_50);
        assertEquals(50, r.comparedAtUsers());
        assertEquals(Kind.QUEUE_MOVED, r.verdict().kind());
        assertEquals(2, r.levels().size());
        Map<String, Object> json = r.toJson();
        Map<?, ?> top = (Map<?, ?>) ((List<?>) json.get("perLevel")).get(1);
        assertEquals(Map.of("runId", base50, "avgMs", 420.0, "p95Ms", 499.0, "poolWaitMsPerRequest", 333.0, "poolWaitShare", 0.8,
                "databaseMsPerRequest", 77.0, "otherMsPerRequest", 10.0, "errorShare", 0.0, "traced", true), top.get("baseline"));
        assertEquals(202.0, ((Map<?, ?>) top.get("experiment")).get("databaseMsPerRequest"));
        assertEquals("QUEUE_MOVED", json.get("classification"));
        Map<?, ?> low = (Map<?, ?>) ((List<?>) json.get("perLevel")).get(0);
        assertEquals(false, ((Map<?, ?>) low.get("baseline")).get("traced"), "a level not on the map is shown, not traced");
    }

    @Test
    void theUnrelatedBookingsAppWhoseWaitDoesNotMove() throws Exception {
        Path graph = BookingsMap.write(tmp.resolve("bookings.rl"));
        String b = "20261127-090000-cccccc-users-050";
        String e = "20261127-092000-dddddd-users-050";
        TestMap.addRun(graph, BookingsMap.run(b, 50, 300, 640));
        TestMap.addRun(graph, BookingsMap.run(e, 50, 290, 630)); // the same 45% wait with a bigger pool
        Comparison.Result r = Comparison.compare(List.of(level(50, b, 300)), List.of(level(50, e, 290)),
                id -> hotspots(graph, id), new Comparison.Change("pool", 100, 20, 600));
        assertEquals(Kind.NO_EFFECT, r.verdict().kind());
        assertEquals("A bigger pool (100 instead of 20) barely changed the slowest 5% at 50 users (640 to 630 ms), still above your "
                + "600 ms target. Database time per request stayed near 90 ms (87 ms after) and the connection wait stayed at 45% of the "
                + "time (45% after), so the pool is not the bottleneck.", r.summary());
    }

    @Test
    void noCommonLevel() {
        Comparison.Result r = Comparison.compare(List.of(level(25, "a", 1)), List.of(level(50, "b", 1)), id -> null, POOL_50);
        assertEquals(Kind.INCONCLUSIVE, r.verdict().kind());
        assertEquals("Inconclusive: the two tests reached no common level.", r.summary());
    }

    static Map<String, Object> level(int users, String runId, double avg) {
        Map<String, Object> m = new java.util.HashMap<>(Map.of("users", users, "avgMs", avg, "errorShare", 0.0));
        if (runId != null) m.put("runId", runId);
        return m;
    }

    static Map<String, Object> hotspots(Path graph, String runId) {
        try {
            return RunQueries.hotspots(graph, "POST", runId.contains("cccccc") || runId.contains("dddddd") ? "/bookings" : "/checkout", runId);
        } catch (Exception e) {
            return null;
        }
    }

    /** A step-up level of the experiment: avg ms, pool wait ms, database ms. */
    static RunStore.RunData experimentRun(String id, long users, double avg, double wait, double db) {
        return new RunStore.RunData(id, "stepup-level", TestMap.CHECKOUT, users, 30.0, "2026-11-27T09:10:00Z", 0.1, 329, 3290,
                avg, avg * 1.2, 0, "2.33.1", 2.8, 0.007,
                List.of(new RunStore.Measured(TestMap.SERVICE, 1, 80.0, 1.2, 0.003, 329, false),
                        new RunStore.Measured(TestMap.REPO, 50, 70.0, 3.0, 0.007, 16450, false)),
                List.of(new RunStore.Observed(TestMap.POSTGRES, 53, db, db / avg)),
                0.01, Map.of("INTERNAL", 0.01),
                List.of(new RunStore.Pooled(TestMap.POOL, 1, wait, wait, wait / avg, 329)), 50L, "start-script override", 0L);
    }
}
