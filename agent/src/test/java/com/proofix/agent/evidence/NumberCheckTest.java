package com.proofix.agent.evidence;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Number extraction, what is ignored, and every tolerance rule, with the plan's examples. */
class NumberCheckTest {

    /** The 26 Nov shape: avg 77 -> 769.4 ms, p95 1137 ms, 52.6 calls, 89.7% waiting, 0 errors. */
    static Ledger night() {
        Ledger l = new Ledger();
        l.addToolResult(Map.of("levels", List.of(
                Map.of("users", 10, "avgMs", 77.0, "p95Ms", 120.0, "errors", 0, "errorShare", 0.0),
                Map.of("users", 100, "avgMs", 769.4, "p95Ms", 1137.0, "errors", 0, "errorShare", 0.0)),
                "secondsPerLevel", 20,
                "budget", Map.of("testsLeft", 4, "secondsLeft", 541)));
        l.addToolResult(Map.of("hotspots", List.of(Map.of("callsPerRequest", 52.6, "selfShare", 0.897))));
        return l;
    }

    static boolean ok(String text) {
        return NumberCheck.unbacked(text, night()).isEmpty();
    }

    static List<String> bad(String text) {
        return NumberCheck.unbacked(text, night());
    }

    @Test
    void milliseconds() {
        assertTrue(ok("770 ms"), "769.4 within 1%");
        assertTrue(ok("769 ms"));
        assertTrue(ok("78 ms"), "77 within 1 ms");
        assertEquals(List.of("800 ms"), bad("800 ms"));
        assertEquals(List.of("80 ms"), bad("80 ms"));
    }

    @Test
    void percentAndShareAreTheSame() {
        assertTrue(ok("89.7% of the time"));
        assertTrue(ok("90%"), "within 0.5 percentage points");
        assertTrue(ok("89.7 percent"));
        assertTrue(ok("a share of 0.897"));
        assertEquals(List.of("95%"), bad("95% of the time waiting"));
        assertTrue(ok("89%"), "0.7 points off, within 1% of 89.7");
        assertEquals(List.of("88%"), bad("88%"));
    }

    @Test
    void bareCountsUseOnePercentAndTheLastDigitRule() {
        assertTrue(ok("53 calls per checkout"), "52.6: within half of the last digit (2 significant digits)");
        assertTrue(ok("100 users"));
        assertTrue(ok("0 errors"));
        Ledger noOne = night();
        assertFalse(NumberCheck.backed(NumberCheck.extract("1 error").get(0), noOne), "1 is not 0");
        assertEquals(List.of("54"), bad("54 calls"));
    }

    @Test
    void secondsAreConvertedAndTheLastDigitRuleNeedsTwoSignificantDigits() {
        assertTrue(ok("1.1 s"), "1050-1150 ms accepts 1137");
        assertEquals(List.of("1 s"), bad("1 s"), "one significant digit: the normal 1% / 1 ms rule");
        assertTrue(ok("0.77 seconds"));
        assertTrue(ok("20 s per level"), "a seconds value");
    }

    @Test
    void ratiosOfTheSameMetric() {
        assertTrue(ok("checkout got 10x slower"), "769.4 / 77 = 9.99");
        assertTrue(ok("about 10 times slower"));
        assertEquals(List.of("20x"), bad("20x slower"));
    }

    @Test
    void numbersThatArePartOfNamesIdsAndListsAreIgnored() {
        for (String ignored : List.of("p95", "gemini-2.5-flash", "run 20261126-201500-abcdef-users-050", "users-050",
                "a possible N+1 pattern", "at 10:15", "the 95th percentile", "HTTP 5xx", "the slowest 5% of requests",
                "1. First\n2) Second", "CartItemRepository.findById2", "/v2/checkout", "#3")) {
            assertEquals(List.of(), bad(ignored), ignored);
        }
        assertEquals(List.of("1.5 s"), bad("1. Waiting 1.5 s"), "the list number is ignored, the time is not");
    }

    @Test
    void thousandsSeparators() {
        assertEquals(1137.0, NumberCheck.extract("1,137 ms").get(0).value());
        assertTrue(ok("1,137 ms"));
        assertEquals(List.of(10.0, 25.0, 50.0), NumberCheck.extract("10, 25, 50").stream().map(NumberCheck.Written::value).toList());
    }

    @Test
    void theBudgetIsNotAMeasurement() {
        assertEquals(List.of("541 seconds"), bad("541 seconds left"));
    }

    @Test
    void numbersThePersonTypedCountOnlyAsBareCounts() {
        Ledger l = night();
        l.addTyped("is it 95% waiting? and what about 300 shoppers?");
        assertEquals(List.of("95%"), NumberCheck.unbacked("Yes, 95%.", l), "typed with %: not accepted");
        assertEquals(List.of(), NumberCheck.unbacked("At 300 shoppers I have not tested.", l));
        assertEquals(List.of("300 ms"), NumberCheck.unbacked("300 ms", l));
    }

    @Test
    void halfOfTheLastDigit() {
        assertEquals(0.5, NumberCheck.halfLastDigit("53"));
        assertEquals(0.05, NumberCheck.halfLastDigit("1.1"), 1e-12);
        assertEquals(0.0, NumberCheck.halfLastDigit("1"));
        assertEquals(0.0, NumberCheck.halfLastDigit("100"), "one significant digit");
        assertEquals(5.0, NumberCheck.halfLastDigit("110"));
        assertEquals(0.5, NumberCheck.halfLastDigit("1137"));
    }

    @Test
    void kindsComeFromTheKey() {
        assertEquals(Ledger.Kind.SHARE, Ledger.kind("selfShare"));
        assertEquals(Ledger.Kind.SHARE, Ledger.kind("unmatchedShare"));
        assertEquals(Ledger.Kind.MS, Ledger.kind("p95Ms"));
        assertEquals(Ledger.Kind.MS, Ledger.kind("totalMsPerRequest"));
        assertEquals(Ledger.Kind.MS, Ledger.kind("msPerCall"));
        assertEquals(Ledger.Kind.SECONDS, Ledger.kind("secondsPerLevel"));
        assertEquals(Ledger.Kind.COUNT, Ledger.kind("callsPerRequest"));
        assertEquals(Ledger.Kind.COUNT, Ledger.kind("users"));
    }
}
