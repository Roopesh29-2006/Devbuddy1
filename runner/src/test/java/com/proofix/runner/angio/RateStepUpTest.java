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
    void aLateTestMachineDoesNotHideACollapse() {
        // sent at the rate, but only a fifth answered: the app fell over, whatever the test machine's lag
        RateLoadGenerator.LevelResult fell = lvl(1000, 193, 8773, 0, true);
        assertTrue(fell.collapsed());
        RateStepUp.Knee k = RateStepUp.knee(List.of(lvl(200, 200, 18, 0, false), lvl(800, 800, 20, 0, false), fell));
        assertEquals(2, k.index());
        assertTrue(k.reason().contains("less exact"), k.reason());
        // late and merely slower: still the test machine's level, left out
        assertNull(RateStepUp.knee(List.of(lvl(200, 200, 18, 0, false), lvl(800, 790, 60, 0, true))));
    }

    @Test
    void kneeOnLatencyThroughputOrErrors() {
        assertNull(RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0, false), lvl(100, 99, 15, 0, false))));
        RateStepUp.Knee k = RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0, false), lvl(100, 99, 25, 0, false)));
        assertEquals(2, k.index());
        assertTrue(k.reason().contains("slowest 5%"));
        k = RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0, false), lvl(100, 54, 14, 0, false)));
        assertEquals(2, k.index());
        assertTrue(k.reason().contains("throughput stopped rising"), k.reason());
        k = RateStepUp.knee(List.of(lvl(25, 25, 10, 0, false), lvl(50, 50, 12, 0.02, false)));
        assertTrue(k.reason().contains("errors reached 2.0%"), k.reason());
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
                new RateStepUp.Plan(25, 100, 2000, Duration.ofSeconds(1), Duration.ofMinutes(5), Duration.ZERO), CAPS, null);
        assertEquals(3, o.levels().size());
        assertTrue(o.targetMeasured());
        assertEquals("the target rate was run", o.stoppedBecause());
        assertTrue(o.notRun().isEmpty());
    }

    @Test
    void stopsOneLevelPastTheKnee() throws Exception {
        VerifiedTarget t = stub(true, 40); // one thread, 40 ms: about 25 per second at most
        RateStepUp.Outcome o = RateStepUp.run(new RateLoadGenerator(RequestAuth.none(), Duration.ofSeconds(5), Duration.ofSeconds(2)),
                List.of(RateLoadGenerator.Page.of(t, "GET /", "GET", "/", null, null)),
                new RateStepUp.Plan(5, 320, 2000, Duration.ofSeconds(2), Duration.ofMinutes(5), Duration.ZERO), CAPS, null);
        assertNotNull(o.knee(), "a knee below the server's capacity");
        assertTrue(o.knee().rate() <= 40, "knee at " + o.knee().rate());
        assertEquals(o.knee().index() + 2, o.levels().size(), "one level past the knee, then stop");
        assertFalse(o.targetMeasured());
        assertTrue(o.notRun().contains(320));
    }

    @Test
    void aLevelEndedByTheStopRuleIsStillTheBreakingPoint() throws Exception {
        // the third PetClinic rehearsal: 60% failed at 800/s, the stop rule ended the level, and no knee was recorded
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            x.sendResponseHeaders(500, -1);
            x.close();
        });
        server.start();
        VerifiedTarget t = VerifiedTarget.loopback("http://127.0.0.1:" + server.getAddress().getPort());
        RateStepUp.Outcome o = RateStepUp.run(new RateLoadGenerator(RequestAuth.none(), Duration.ofSeconds(5), Duration.ofSeconds(2)),
                List.of(RateLoadGenerator.Page.of(t, "GET /", "GET", "/", null, null)),
                new RateStepUp.Plan(20, 40, 2000, Duration.ofSeconds(8), Duration.ofMinutes(5), Duration.ZERO), CAPS, null);
        assertTrue(o.stoppedBecause().startsWith("the stop rule"), o.stoppedBecause());
        assertNotNull(o.knee(), "the stopped level is the breaking point");
        assertEquals(0, o.knee().index());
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
