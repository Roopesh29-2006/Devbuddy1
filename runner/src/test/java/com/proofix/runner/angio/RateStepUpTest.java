package com.proofix.runner.angio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateStepUpTest {

    /** A synthetic level: answers = errors + ok, errors as 5xx. */
    static RateLoadGenerator.LevelResult lvl(double rate, double throughput, double p95Ms, double errShare, boolean limited) {
        long answered = Math.round(throughput * 10);
        long errs = Math.round(answered * errShare);
        return new RateLoadGenerator.LevelResult(rate, Math.round(rate * 10), Math.round(rate * 10), answered, answered - errs, 0, 0,
                Map.of("timeout", 0L, "4xx", 0L, "5xx", errs, "connection", 0L), Map.of(), rate, throughput, throughput,
                (long) (p95Ms * 0.6e6), (long) (p95Ms * 0.5e6), (long) (p95Ms * 1e6), (long) (p95Ms * 1.5e6), (long) (p95Ms * 2e6),
                List.of(), new RateLoadGenerator.Health(1, 2, 0.1, 0.5, 0, limited, limited ? "late" : ""), null, 10_000_000_000L, 0);
    }

    @Test
    void ladderDoublesAndEndsAtTheTargetOrTheCap() {
        assertEquals(List.of(25, 50, 100, 200, 400, 800, 1000), RateStepUp.ladder(25, 1000, 2000));
        assertEquals(List.of(25, 50, 100, 200, 400, 800, 1600, 2000), RateStepUp.ladder(25, 5000, 2000));
        assertEquals(List.of(10), RateStepUp.ladder(25, 10, 2000));
    }

    @Test
    void aLateTestMachineNeverMakesABreakingPoint() {
        // sent at the rate, only a fifth answered, but the test machine was late: inconclusive, not the app's knee
        RateLoadGenerator.LevelResult fell = lvl(1000, 193, 8773, 0, true);
        assertTrue(fell.collapsed());
        assertNull(RateStepUp.knee(List.of(lvl(200, 200, 18, 0, false), lvl(800, 800, 20, 0, false), fell)));
        assertTrue(RateStepUp.machineOverloaded(fell).contains("overloaded"));
        // late and merely slower: still the test machine's level, left out
        assertNull(RateStepUp.knee(List.of(lvl(200, 200, 18, 0, false), lvl(800, 790, 90, 0, true))));
    }

    @Test
    void kneeOnLatencyThroughputOrErrors() {
        assertNull(RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0, false), lvl(100, 99, 15, 0, false))));
        RateStepUp.Knee k = RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0, false), lvl(100, 99, 61, 0, false)));
        assertEquals(2, k.index());
        assertTrue(k.reason().contains("slowest 5%"));
        k = RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0, false), lvl(100, 54, 14, 0, false)));
        assertEquals(2, k.index());
        assertTrue(k.reason().contains("throughput stopped rising"), k.reason());
        k = RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0.02, false)));
        assertTrue(k.reason().contains("errors reached 2.0%"), k.reason());
    }

    @Test
    void aFastAppThatGetsALittleSlowerGetsANoteNotAKnee() throws Exception {
        List<RateLoadGenerator.LevelResult> ls = List.of(lvl(25, 25, 12.6, 0, false), lvl(50, 50, 27, 0, false), lvl(100, 100, 90, 0, true));
        assertNull(RateStepUp.knee(ls));
        assertEquals("Got slower at 50 requests per second (slowest 5% went from 12.6 ms to 27.0 ms) but still fast: not a breaking point.",
                RateStepUp.gotSlower(ls), "the level limited by the test machine is left out");
        // and it neither re-runs the level nor stops before the target
        RateStepUp.Outcome o = RateStepUp.run(script(lvl(25, 25, 12.6, 0, false), lvl(50, 50, 27, 0, false), lvl(100, 100, 27, 0, false)),
                onePage(), new RateStepUp.Plan(25, 100, 2000, Duration.ofSeconds(1), Duration.ofMinutes(5), Duration.ZERO, Duration.ZERO, 1.0), CAPS, null);
        assertNull(o.recheck());
        assertTrue(o.targetMeasured());
        // a fast app that stops keeping up is still caught by its throughput
        assertNotNull(RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 26, 24, 0, false))));
    }

    @Test
    void aLevelLimitedByTheTestMachineIsNeverTheKneeUnlessTheAppFellOver() {
        assertNull(RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 40, 90, 0.05, true))));
    }

    HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    VerifiedTarget stub(boolean single, long ms) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1000);
        server.setExecutor(single ? Executors.newSingleThreadExecutor() : Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        server.start();
        return VerifiedTarget.loopback("http://127.0.0.1:" + server.getAddress().getPort());
    }

    static final RateLoadGenerator.Caps CAPS = new RateLoadGenerator.Caps(2000, Duration.ofSeconds(60), 0.2, 5);

    @Test
    void stopsWhenTheTargetRateWasMeasured() throws Exception {
        VerifiedTarget t = stub(false, 1);
        RateStepUp.Outcome o = RateStepUp.run(new RateLoadGenerator(RequestAuth.none(), Duration.ofSeconds(5), Duration.ofSeconds(2)),
                List.of(RateLoadGenerator.Page.of(t, "GET /", "GET", "/", null, null)),
                new RateStepUp.Plan(25, 100, 2000, Duration.ofSeconds(1), Duration.ofMinutes(5), Duration.ZERO, Duration.ZERO, 1.0), CAPS, null);
        assertEquals(3, o.levels().size());
        assertTrue(o.targetMeasured());
        assertEquals("the target rate was run", o.stoppedBecause());
        assertTrue(o.notRun().isEmpty());
    }

    /** A scripted generator: each call returns the next result. */
    static RateStepUp.Sender script(RateLoadGenerator.LevelResult... results) {
        java.util.Iterator<RateLoadGenerator.LevelResult> it = List.of(results).iterator();
        return (pages, spec, caps, progress) -> it.next();
    }

    static List<RateLoadGenerator.Page> onePage() throws Exception {
        return List.of(RateLoadGenerator.Page.of(VerifiedTarget.loopback("http://127.0.0.1:9"), "GET /", "GET", "/", null, null));
    }

    static RateStepUp.Plan plan(int start, int target) {
        return new RateStepUp.Plan(start, target, 2000, Duration.ofSeconds(30), Duration.ofMinutes(15), Duration.ZERO, Duration.ZERO);
    }

    /** A level with its errors split by kind, and an optional stop reason. */
    static RateLoadGenerator.LevelResult lvl(double rate, double sentRate, double throughput, double p95Ms, long timeouts, long fivexx,
                                             long connection, boolean limited, String stop) {
        long sent = Math.round(sentRate * 30);
        long answered = Math.round(throughput * 30);
        return new RateLoadGenerator.LevelResult(rate, Math.round(rate * 30), sent, answered, Math.max(0, answered - fivexx), 0, 0,
                Map.of("timeout", timeouts, "4xx", 0L, "5xx", fivexx, "connection", connection), Map.of(), sentRate, throughput, throughput,
                (long) (p95Ms * 0.6e6), (long) (p95Ms * 0.5e6), (long) (p95Ms * 1e6), (long) (p95Ms * 1.5e6), (long) (p95Ms * 2e6),
                List.of(), new RateLoadGenerator.Health(limited ? 466 : 1, 2, 0.1, 0.5, 0, limited, limited ? "requests left up to 466 ms late (p99)" : ""),
                stop, 30_000_000_000L, 0);
    }

    static RateLoadGenerator.LevelResult fine(double rate) {
        return lvl(rate, rate, rate, 19, 0, 0, 0, false, null);
    }

    @Test
    void theFirstRehearsalsCollapseIsInconclusiveNotABreakingPoint() throws Exception {
        // rehearsal 1, from its console numbers: 25-800/s fine at about 19 ms; 1,000/s: 998 sent, 193 answered,
        // 9,259 timeouts, requests left up to 466 ms late. Re-run: the same.
        RateLoadGenerator.LevelResult fell = lvl(1000, 998, 193, 8773, 9259, 0, 0, true, null);
        assertNotNull(RateStepUp.machineOverloaded(fell));
        RateStepUp.Outcome o = RateStepUp.run(script(fine(25), fine(50), fine(100), fine(200), fine(400), fine(800), fell, fell),
                onePage(), plan(25, 1000), CAPS, null);
        assertNull(o.knee(), "a late test machine is never the app's breaking point");
        assertTrue(o.inconclusive());
        assertTrue(o.recheck().machine());
        assertTrue(o.recheck().why().contains("466 ms late"), o.recheck().why());
        assertFalse(o.targetMeasured());
        assertTrue(o.stoppedBecause().contains("overloaded"), o.stoppedBecause());
    }

    @Test
    void connectionErrorsOnThisMachineAreNotTheAppFailing() throws Exception {
        // the generator kept up, but the failures are refused or reset connections here: port or socket exhaustion
        RateLoadGenerator.LevelResult ports = lvl(800, 800, 500, 30, 100, 50, 6000, false, null);
        assertTrue(RateStepUp.looksFailing(ports));
        assertTrue(RateStepUp.machineOverloaded(ports).startsWith("the test machine was overloaded (6000 requests failed to connect"),
                RateStepUp.machineOverloaded(ports));
        assertNull(RateStepUp.knee(List.of(fine(400), ports)));
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), ports, fine(800)), onePage(), plan(400, 1000), CAPS, null);
        assertTrue(o.inconclusive());
        assertTrue(o.recheck().machine());
        // server-side failures with the generator keeping up: the app's
        RateLoadGenerator.LevelResult app = lvl(800, 800, 300, 9000, 6000, 1000, 10, false, null);
        assertNull(RateStepUp.machineOverloaded(app));
        assertEquals(1, RateStepUp.knee(List.of(fine(400), app)).index());
    }

    @Test
    void aBreakingPointConfirmedByItsRerunStands() throws Exception {
        RateLoadGenerator.LevelResult slow = lvl(800, 800, 520, 900, 0, 0, 0, false, null);
        RateLoadGenerator.LevelResult slowAgain = lvl(800, 800, 510, 1000, 0, 0, 0, false, null);
        RateStepUp.Outcome o = RateStepUp.run(script(fine(200), fine(400), slow, slowAgain, lvl(1000, 1000, 500, 3000, 0, 0, 0, false, null)),
                onePage(), plan(200, 1000), CAPS, null);
        assertNotNull(o.knee());
        assertEquals(2, o.knee().index());
        assertFalse(o.inconclusive());
        assertTrue(o.recheck().confirmed());
        assertSame(slowAgain, o.recheck().again());
        assertEquals(4, o.levels().size(), "the re-run is not a level; one level past the knee was run");
    }

    @Test
    void aRerunThatDisagreesByMoreThan30PercentIsInconclusiveWithBothNumbers() throws Exception {
        RateLoadGenerator.LevelResult fell = lvl(800, 799, 140, 9512, 0, 14000, 0, false, "more than 20% of requests failed for 5 seconds in a row");
        RateLoadGenerator.LevelResult fine = fine(800);
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), fell, fine), onePage(), plan(400, 1000), CAPS, null);
        assertNull(o.knee());
        assertTrue(o.inconclusive());
        assertFalse(o.recheck().machine());
        assertTrue(o.recheck().why().contains("9512 ms then 19.0 ms"), o.recheck().why());
        assertTrue(o.recheck().why().contains("then 0.0%"), o.recheck().why());
    }

    @Test
    void aLevelEndedByTheStopRuleIsStillTheBreakingPointWhenTheRerunAgrees() throws Exception {
        // rehearsal 3 had no knee because the stop rule ended the level before the check
        RateLoadGenerator.LevelResult fell = lvl(800, 799, 140, 9512, 0, 14000, 0, false, "more than 20% of requests failed for 5 seconds in a row");
        RateLoadGenerator.LevelResult again = lvl(800, 800, 150, 9100, 0, 13500, 0, false, "more than 20% of requests failed for 5 seconds in a row");
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), fell, again), onePage(), plan(400, 1000), CAPS, null);
        assertTrue(o.stoppedBecause().startsWith("the stop rule"), o.stoppedBecause());
        assertNotNull(o.knee());
        assertEquals(1, o.knee().index());
        assertTrue(o.recheck().confirmed());
    }

    @Test
    void headroomRatesStopAtTwiceTheTargetOrTheCap() {
        assertEquals(List.of(1500, 2000), RateStepUp.headroomRates(1000, 2.0, 2000));
        assertEquals(List.of(1200), RateStepUp.headroomRates(1000, 2.0, 1200));
        assertEquals(List.of(), RateStepUp.headroomRates(1000, 2.0, 1000));
        assertEquals(List.of(), RateStepUp.headroomRates(1000, 1.0, 2000));
    }

    @Test
    void afterTheTargetItStepsOnToTwiceTheTargetAndReportsTheHeadroom() throws Exception {
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), fine(800), fine(1000), fine(1500), fine(2000)), onePage(), plan(400, 1000), CAPS, null);
        assertTrue(o.targetMeasured());
        assertEquals(RateStepUp.HeadroomKind.FINE, o.headroom().kind());
        assertEquals("still fine at 2,000 requests per second (2.0x the target)", o.headroom().text());
        assertEquals(3, o.headroom().fromIndex());
        assertTrue(o.isHeadroom(4) && !o.isHeadroom(2));
        assertNull(o.knee(), "slowing past the target is headroom, not the breaking point");
        assertEquals(2, Capacity.predict(o.levels(), 1000, true).measuredLevel(), "the verdict reads the target level");
    }

    @Test
    void headroomSaysWhereItStartsSlowing() throws Exception {
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), fine(800), fine(1000), lvl(1500, 1500, 1500, 90, 0, 0, 0, false, null)),
                onePage(), plan(400, 1000), CAPS, null);
        assertEquals(RateStepUp.HeadroomKind.SLOWS, o.headroom().kind());
        assertTrue(o.headroom().text().startsWith("starts slowing at 1,500 requests per second (1.5x the target)"), o.headroom().text());
        assertNull(o.knee());
        assertEquals(4, o.levels().size());
    }

    @Test
    void headroomLimitedByTheTestMachineSaysSo() throws Exception {
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), fine(800), fine(1000), lvl(1500, 1400, 1400, 25, 0, 0, 0, true, null)),
                onePage(), plan(400, 1000), CAPS, null);
        assertEquals(RateStepUp.HeadroomKind.MACHINE, o.headroom().kind());
        assertTrue(o.headroom().text().startsWith("not measured above 1,000 requests per second: at 1,500 per second the test machine"), o.headroom().text());
        assertTrue(o.headroom().text().contains("remote mode"));
        assertNull(o.recheck(), "headroom levels never make the run inconclusive");
    }

    @Test
    void noHeadroomWithinTheRateCap() throws Exception {
        RateStepUp.Outcome o = RateStepUp.run(script(fine(400), fine(800), fine(1000)), onePage(), plan(400, 1000),
                new RateLoadGenerator.Caps(1000, Duration.ofSeconds(60), 0.2, 5), null);
        assertEquals(RateStepUp.HeadroomKind.NOT_RUN, o.headroom().kind());
        assertTrue(o.headroom().text().contains("rate cap of 1,000"), o.headroom().text());
        assertFalse(o.isHeadroom(2));
    }

    @Test
    void noTimeToRerunIsInconclusive() throws Exception {
        RateLoadGenerator.LevelResult slow = lvl(400, 400, 260, 900, 0, 0, 0, false, null);
        RateStepUp.Plan tight = new RateStepUp.Plan(200, 1000, 2000, Duration.ofSeconds(30), Duration.ofSeconds(70), Duration.ZERO, Duration.ZERO);
        RateStepUp.Outcome o = RateStepUp.run(script(fine(200), slow), onePage(), tight, CAPS, null);
        assertTrue(o.inconclusive());
        assertNull(o.recheck().again());
        assertTrue(o.recheck().why().contains("no time"), o.recheck().why());
    }

    @Test
    void theTotalTimeCapStopsBeforeALevel() throws Exception {
        VerifiedTarget t = stub(false, 0);
        RateStepUp.Outcome o = RateStepUp.run(new RateLoadGenerator(RequestAuth.none(), Duration.ofSeconds(5), Duration.ofSeconds(2)),
                List.of(RateLoadGenerator.Page.of(t, "GET /", "GET", "/", null, null)),
                new RateStepUp.Plan(10, 1000, 2000, Duration.ofSeconds(30), Duration.ofSeconds(31), Duration.ZERO), CAPS, null);
        assertEquals(0, o.levels().size());
        assertTrue(o.stoppedBecause().contains("time cap"));
    }
}
