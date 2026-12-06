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

    @Test
    void aCollapseAtTheTargetIsAMeasuredNoEvenOnALateTestMachine() {
        // the PetClinic rehearsal: 998 sent per second, 193 answered, the test machine late
        var ok = RateReportTest.level(800, 800, 12, 20, 0, false);
        var fell = RateReportTest.level(1000, 193, 5735, 8773, 0.68, true);
        RateStepUp.Outcome o = new RateStepUp.Outcome(List.of(ok, fell), RateStepUp.knee(List.of(ok, fell)), "x", true, List.of(), Duration.ZERO);
        Capacity.Prediction p = Capacity.predict(o.levels(), 1000, true);
        RateTest.Verdict v = RateTest.verdict(o, p, 1000);
        assertEquals(RateTest.Answer.NO, v.answer());
        assertEquals(Capacity.Label.MEASURED, v.label());
        assertTrue(v.text().contains("68.0%"), v.text());
        assertEquals(1, o.knee().index());
    }

    @Test
    void aCollapseBelowTheTargetIsAMeasuredNo() {
        // the third PetClinic rehearsal: every level late, 800/s collapsed, 1,000/s never run
        var a = RateReportTest.level(400, 400, 34, 605, 0, true);
        var fell = RateReportTest.level(800, 140, 5453, 9512, 0.60, true);
        RateStepUp.Outcome o = new RateStepUp.Outcome(List.of(a, fell), RateStepUp.knee(List.of(a, fell)), "x", false, List.of(1000), Duration.ZERO);
        Capacity.Prediction p = Capacity.predict(o.levels(), 1000, false);
        RateTest.Verdict v = RateTest.verdict(o, p, 1000);
        assertEquals(RateTest.Answer.NO, v.answer());
        assertEquals(Capacity.Label.MEASURED, v.label());
        assertTrue(v.text().contains("below the target of 1,000"), v.text());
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
