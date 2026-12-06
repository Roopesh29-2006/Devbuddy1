package com.proofix.agent.evidence;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The agent may not present a predicted number as measured. */
class PredictedNumbersTest {

    static Ledger ledger() {
        Ledger l = new Ledger();
        l.addToolResult(Map.of(
                "measured", Map.of("label", "MEASURED", "levels", List.of(Map.of("p95Ms", 120.0, "rate", 200))),
                "prediction", Map.of("label", "PREDICTED", "capacityPerSecond", 640.0, "p95AtTargetMs", 2400.0)));
        return l;
    }

    @Test
    void measuredNumbersNeedNoLabel() {
        assertEquals(List.of(), NumberCheck.unbacked("At 200 requests per second the slowest 5% took 120 ms.", ledger()));
    }

    @Test
    void aPredictedNumberWrittenAsMeasuredIsRejected() {
        List<String> bad = NumberCheck.unbacked("The app handles 640 requests per second. At the target, p95 is 2400 ms.", ledger());
        assertEquals(List.of("640" + NumberCheck.PREDICTED_AS_MEASURED, "2400 ms" + NumberCheck.PREDICTED_AS_MEASURED), bad);
    }

    @Test
    void aPredictedNumberSaidToBePredictedIsAccepted() {
        assertEquals(List.of(), NumberCheck.unbacked("DevBuddy predicts a capacity of about 640 requests per second. "
                + "At the target the slowest 5% is expected near 2400 ms (estimate, low confidence).", ledger()));
    }

    @Test
    void decimalsDoNotEndTheSentence() {
        assertTrue(NumberCheck.unbacked("Predicted: 1.5 s then 640 requests per second.", ledger()).stream()
                .noneMatch(s -> s.startsWith("640")));
    }
}
