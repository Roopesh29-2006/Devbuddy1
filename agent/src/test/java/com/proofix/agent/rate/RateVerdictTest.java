package com.proofix.agent.rate;

import com.proofix.agent.evidence.Ledger;
import com.proofix.runner.angio.Capacity;
import com.proofix.runner.angio.RateStepUp;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The verdict from a prediction: every predicted number labelled; the low-confidence wording passes through. */
class RateVerdictTest {

    static final RateStepUp.Outcome NONE = new RateStepUp.Outcome(List.of(), null, "x", false, List.of(), Duration.ZERO);
    static final Capacity.Fit FIT = new Capacity.Fit(10, 0.05, 0.001, 0);

    static Capacity.Prediction pred(Capacity.Range cap, Capacity.Range p95, boolean over, Capacity.Confidence c) {
        return new Capacity.Prediction(Capacity.Label.PREDICTED, null, 1000, 200, FIT, cap, p95, over ? null : 0.0, over, c,
                List.of("the target is 5.0x the highest measured rate (more than 3x is a long extrapolation)"), 4);
    }

    @Test
    void overCapacityIsProbablyNot() {
        RateTest.Verdict v = RateTest.verdict(NONE, pred(new Capacity.Range(400, 350, 470), null, true, Capacity.Confidence.LOW), 1000);
        assertEquals(RateTest.Answer.PROBABLY_NOT, v.answer());
        assertTrue(v.text().startsWith("Probably not (PREDICTED, low confidence)"), v.text());
        assertTrue(v.text().contains("350 to 470"), v.text());
    }

    @Test
    void withinTheGoalIsProbablyYesAndSpanningIsUnclear() {
        assertEquals(RateTest.Answer.PROBABLY_YES, RateTest.verdict(NONE, pred(new Capacity.Range(3000, 2500, 3500),
                new Capacity.Range(200, 150, 300), false, Capacity.Confidence.MEDIUM), 1000).answer());
        assertEquals(RateTest.Answer.UNCLEAR, RateTest.verdict(NONE, pred(new Capacity.Range(3000, 2500, 3500),
                new Capacity.Range(800, 500, 1500), false, Capacity.Confidence.MEDIUM), 1000).answer());
    }

    /** A step-up whose generator returns these results in turn (levels, then the re-run). */
    static RateStepUp.Outcome run(int start, int target, com.proofix.runner.angio.RateLoadGenerator.LevelResult... results) throws Exception {
        java.util.Iterator<com.proofix.runner.angio.RateLoadGenerator.LevelResult> it = List.of(results).iterator();
        return RateStepUp.run((pages, spec, caps, progress) -> it.next(),
                List.of(com.proofix.runner.angio.RateLoadGenerator.Page.of(com.proofix.runner.angio.VerifiedTarget.loopback("http://127.0.0.1:9"),
                        "GET /", "GET", "/", null, null)),
                new RateStepUp.Plan(start, target, 2000, Duration.ofSeconds(30), Duration.ofMinutes(15), Duration.ZERO, Duration.ZERO),
                new com.proofix.runner.angio.RateLoadGenerator.Caps(2000, Duration.ofSeconds(120), 0.2, 5), null);
    }

    static RateTest.Verdict verdict(RateStepUp.Outcome o) {
        return RateTest.verdict(o, Capacity.predict(o.levels(), 1000, o.targetMeasured()), 1000);
    }

    @Test
    void theFirstRehearsalIsInconclusiveNotNo() throws Exception {
        // rehearsal 1, from its saved numbers: 25-800/s fine (p95 about 19 ms); 1,000/s: 998 sent, 193 answered,
        // 9,259 of about 59,900 failed, the test machine late. The old rules said "No (MEASURED)".
        var fell = RateReportTest.level(1000, 193, 5735, 8773, 0.155, true);
        RateStepUp.Outcome o = run(25, 1000, RateReportTest.level(25, 25, 12, 19, 0, false), RateReportTest.level(50, 50, 12, 19, 0, false),
                RateReportTest.level(100, 100, 12, 19, 0, false), RateReportTest.level(200, 200, 12, 19, 0, false),
                RateReportTest.level(400, 400, 12, 19, 0, false), RateReportTest.level(800, 800, 12, 20, 0, false), fell, fell);
        RateTest.Verdict v = verdict(o);
        assertEquals(RateTest.Answer.INCONCLUSIVE, v.answer(), v.text());
        assertTrue(v.text().startsWith("Inconclusive: at 1,000 requests per second the test machine was overloaded"), v.text());
        assertTrue(v.text().contains("close other apps") && v.text().contains("remote mode"), v.text());
        assertTrue(o.knee() == null);
    }

    @Test
    void theThirdRehearsalIsInconclusiveToo() throws Exception {
        // every level late, 800/s: 799 sent, 140 answered, 60% failed, stopped by the stop rule
        var late = RateReportTest.level(400, 400, 34, 605, 0, true);
        var fell = RateReportTest.level(800, 140, 5453, 9512, 0.60, true);
        RateTest.Verdict v = verdict(run(400, 1000, late, fell, fell));
        assertEquals(RateTest.Answer.INCONCLUSIVE, v.answer(), v.text());
    }

    @Test
    void rerunsThatDisagreeAreInconclusiveWithBothNumbers() throws Exception {
        var ok = RateReportTest.level(400, 400, 12, 19, 0, false);
        var fell = RateReportTest.level(800, 300, 5453, 9512, 0.60, false);
        var fine = RateReportTest.level(800, 800, 12, 20, 0, false);
        RateTest.Verdict v = verdict(run(400, 1000, ok, fell, fine));
        assertEquals(RateTest.Answer.INCONCLUSIVE, v.answer(), v.text());
        assertTrue(v.text().contains("9512 ms then 20.0 ms") && v.text().contains("60.0% then 0.0%"), v.text());
        assertTrue(v.text().contains("remote mode"), v.text());
    }

    @Test
    void aConfirmedCollapseBelowTheTargetIsAMeasuredNo() throws Exception {
        // the generator kept up and the app's side failed, twice
        var ok = RateReportTest.level(400, 400, 12, 19, 0, false);
        var fell = RateReportTest.level(800, 300, 5453, 9512, 0.60, false);
        var again = RateReportTest.level(800, 290, 5600, 9800, 0.62, false);
        RateStepUp.Outcome o = run(400, 1000, ok, fell, again, RateReportTest.level(1000, 280, 6000, 11000, 0.7, false));
        RateTest.Verdict v = verdict(o);
        assertEquals(RateTest.Answer.NO, v.answer(), v.text());
        assertEquals(Capacity.Label.MEASURED, v.label());
        assertTrue(v.text().contains("below the target of 1,000") && v.text().contains("re-run after a cool-down agreed"), v.text());
    }
    @Test
    @SuppressWarnings("unchecked")
    void thePredictionBlockIsPredictedInTheLedger() {
        Map<String, Object> at = RateJson.atTarget(pred(new Capacity.Range(640, 600, 700), new Capacity.Range(2400, 2000, 2900), false,
                Capacity.Confidence.LOW));
        assertEquals("PREDICTED", at.get("label"));
        assertEquals("LOW", at.get("confidence"));
        Ledger l = new Ledger();
        l.addToolResult(Map.of("atTarget", at));
        assertTrue(l.values().stream().filter(v -> v.key().equals("capacityPerSecond")).allMatch(Ledger.Value::predicted));
        assertTrue(((List<String>) at.get("why")).get(0).contains("extrapolation"));
    }
}
