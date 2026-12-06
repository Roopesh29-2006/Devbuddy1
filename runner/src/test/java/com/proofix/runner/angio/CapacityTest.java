package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** USL fit and prediction on synthetic data; MEASURED vs PREDICTED; the low-confidence rule. */
class CapacityTest {

    static final Capacity.Fit TRUE = new Capacity.Fit(10, 0.05, 0.001, 0);

    /** A level on the true curve at concurrency n: throughput X(n), mean latency n/X, p95 = 2x mean. */
    static RateLoadGenerator.LevelResult at(double n, boolean limited) {
        double x = TRUE.x(n);
        long mean = Math.round(n / x * 1e9);
        return new RateLoadGenerator.LevelResult(x, 100, 100, 100, 100, 0, 0,
                Map.of("timeout", 0L, "4xx", 0L, "5xx", 0L, "connection", 0L), Map.of(), x, x, x,
                mean, mean, 2 * mean, 3 * mean, 4 * mean, List.of(),
                new RateLoadGenerator.Health(1, 1, 0.1, 0.5, 0, limited, limited ? "late" : ""), null, 1, 0);
    }

    static List<RateLoadGenerator.LevelResult> levels(double... ns) {
        List<RateLoadGenerator.LevelResult> out = new ArrayList<>();
        for (double n : ns) out.add(at(n, false));
        return out;
    }

    @Test
    void theFitRecoversAKnownCurve() {
        Capacity.Fit f = Capacity.fit(Capacity.points(levels(1, 2, 4, 8, 16, 32)));
        double trueCap = TRUE.capacity();
        assertTrue(Math.abs(f.capacity() - trueCap) / trueCap < 0.05, f + " vs " + trueCap);
        assertTrue(Math.abs(f.peakN() - TRUE.peakN()) / TRUE.peakN() < 0.15, "peak " + f.peakN());
    }

    @Test
    void aNearbyTargetIsPredictedWithARangeAndGoodConfidence() {
        List<RateLoadGenerator.LevelResult> ls = levels(1, 2, 4, 8, 12);
        double highest = ls.get(4).sentRate();
        double target = highest * 1.2;
        assertTrue(target < TRUE.capacity());
        Capacity.Prediction p = Capacity.predict(ls, target, false);
        assertEquals(Capacity.Label.PREDICTED, p.label());
        assertNotNull(p.p95AtTargetMs());
        assertTrue(p.p95AtTargetMs().low() <= p.p95AtTargetMs().value() && p.p95AtTargetMs().value() <= p.p95AtTargetMs().high());
        double n = TRUE.nAt(target);
        double trueP95 = 2 * n / target * 1000;
        assertTrue(Math.abs(p.p95AtTargetMs().value() - trueP95) / trueP95 < 0.15, p.p95AtTargetMs() + " vs " + trueP95);
        assertTrue(p.capacity().low() <= p.capacity().value() && p.capacity().value() <= p.capacity().high());
        assertFalse(p.confidence() == Capacity.Confidence.LOW, p.why().toString());
        assertEquals(5, p.pointsUsed());
    }

    @Test
    void aFarTargetIsLowConfidence() {
        List<RateLoadGenerator.LevelResult> ls = levels(1, 2, 4);
        Capacity.Prediction p = Capacity.predict(ls, ls.get(2).sentRate() * 4, false);
        assertEquals(Capacity.Confidence.LOW, p.confidence());
        assertTrue(p.why().stream().anyMatch(w -> w.contains("extrapolation")), p.why().toString());
    }

    @Test
    void aTargetAboveCapacityHasNoFiniteP95() {
        Capacity.Prediction p = Capacity.predict(levels(1, 2, 4, 8, 16, 32), TRUE.capacity() * 1.5, false);
        assertTrue(p.overCapacity());
        assertNull(p.p95AtTargetMs());
        assertNull(p.errorShareAtTarget());
    }

    @Test
    void aMeasuredTargetIsNotPredicted() {
        Capacity.Prediction p = Capacity.predict(levels(1, 2, 4), 10, true);
        assertEquals(Capacity.Label.MEASURED, p.label());
        assertNull(p.fit());
        assertNull(p.capacity());
        assertNull(p.p95AtTargetMs());
    }

    @Test
    void levelsLimitedByTheTestMachineAreLeftOut() {
        List<RateLoadGenerator.LevelResult> ls = levels(1, 2, 4);
        ls.add(at(30, true));
        assertEquals(3, Capacity.points(ls).size());
        Capacity.Prediction p = Capacity.predict(ls, 1000, false);
        assertEquals(ls.get(2).sentRate(), p.highestMeasuredRate(), 1e-9);
    }

    @Test
    void tooFewPointsCannotBeFitted() {
        Capacity.Prediction p = Capacity.predict(levels(1), 100, false);
        assertEquals(Capacity.Confidence.LOW, p.confidence());
        assertNull(p.fit());
    }
}
