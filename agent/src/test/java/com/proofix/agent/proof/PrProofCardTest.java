package com.proofix.agent.proof;

import com.proofix.agent.journey.JourneyResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for {@link PrProofCard}: Markdown, SVG, verdicts, and no claims about servers or money. */
class PrProofCardTest {

    @Test
    void generatesProvenMarkdownAndSvg() {
        PrProofCard.Input in = PrProofCard.fromLoadRun(
                "branch fix/batch-query",
                "POST /accounts",
                800.0,
                160.0,
                500,
                50,
                60.0,
                240.0,
                42,
                42);

        PrProofCard.Card card = PrProofCard.generate(in);
        assertEquals("PROVEN", card.verdict());
        assertEquals(80.0, card.improvementPct(), 0.01);
        assertTrue(card.note().contains("not with production"), card.note());
        String all = (card.markdown() + card.svg() + card.toJson()).toLowerCase(java.util.Locale.ROOT);
        for (String claim : List.of("instance", "saving", "/mo", "cloud", "capacity")) assertTrue(!all.contains(claim), "never measured: " + claim);

        // Markdown checks
        assertTrue(card.markdown().contains("PROVEN"));
        assertTrue(card.markdown().contains("800 ms"));
        assertTrue(card.markdown().contains("160 ms"));
        assertTrue(card.markdown().contains("-80% faster"));
        assertTrue(card.markdown().contains("42/42 passed"));

        // SVG checks
        assertTrue(card.svg().startsWith("<svg "));
        assertTrue(card.svg().endsWith("</svg>"));
        assertTrue(card.svg().contains("PROVEN"));
        assertTrue(card.svg().contains("800 ms"));
        assertTrue(card.svg().contains("160 ms"));
        assertTrue(card.svg().contains("-80% faster"));
        assertTrue(card.svg().contains("42/42 passed"));
        assertTrue(card.svg().contains("#22c55e"), "PROVEN uses green accent");
    }

    /** A single check has no before: no verdict, no improvement and no savings. */
    @Test
    void oneMeasurementIsNeverAnImprovement() {
        PrProofCard.Card card = PrProofCard.generate(PrProofCard.measured("shop (python)", "GET /a", 180, 500, 20, 90));
        assertEquals("MEASURED", card.verdict());
        assertEquals(null, card.improvementPct());
        assertTrue(card.markdown().contains("no fix compared"), card.markdown());
        assertTrue(card.markdown().contains("Nothing was compared"), card.markdown());
        assertTrue(card.markdown().contains(com.proofix.agent.app.FullSpeed.line()) && card.svg().contains(com.proofix.agent.app.FullSpeed.line()), card.markdown());
    }

    @Test
    void marksImprovedWhenTargetNotMetOrTestsNotRun() {
        PrProofCard.Input noTests = PrProofCard.fromLoadRun(
                "branch fix/cache",
                "GET /products",
                600.0,
                300.0,
                500,
                25,
                null,
                null,
                null,
                null);
        assertEquals("IMPROVED", noTests.verdict());

        PrProofCard.Card card = PrProofCard.generate(noTests);
        assertTrue(card.svg().contains("#38bdf8"), "IMPROVED uses blue accent");
        assertTrue(card.markdown().contains("Not run"));
    }

    @Test
    void marksBrokeSomethingWhenTestsFailAndSaysNotToMerge() {
        PrProofCard.Input broken = PrProofCard.fromLoadRun(
                "branch fix/broken-refactor",
                "POST /payments",
                900.0,
                100.0,
                500,
                50,
                50.0,
                200.0,
                40,
                42);

        PrProofCard.Card card = PrProofCard.generate(broken);
        assertEquals("BROKE SOMETHING", card.verdict());
        assertTrue(card.note().contains("Don't merge"), card.note());
        assertTrue(card.markdown().contains("What broke"));
        assertTrue(card.markdown().contains("2 of 42 tests failed"));
        assertTrue(card.svg().contains("#f87171"), "BROKE SOMETHING uses red accent");
    }

    @Test
    void parsesProveToolResultMapAndEscapesXmlInSvg() {
        Map<String, Object> proveMap = Map.of(
                "what", "branch fix/<xss>&\"quote\"",
                "page", "GET /search?a=1&b=2",
                "result", "PROVEN",
                "beforeP95Ms", 1200.0,
                "afterP95Ms", 240.0,
                "comparedAtUsers", 100,
                "testsAfter", Map.of("passed", 15, "failed", 0, "skipped", 0, "summary", "15 passed"),
                "beforeRunIds", List.of("run-b1"),
                "afterRunIds", List.of("run-a1"));

        PrProofCard.Input in = PrProofCard.fromProofMap(proveMap, 500);
        PrProofCard.Card card = PrProofCard.generate(in);
        assertEquals("PROVEN", card.verdict());
        assertTrue(card.svg().contains("&lt;xss&gt;&amp;&quot;quote&quot;"));
        assertTrue(card.markdown().contains("run-b1"));
        assertTrue(card.markdown().contains("run-a1"));
        assertNotNull(card.toJson().get("svg"));
        assertNotNull(card.toJson().get("markdown"));
    }

    @Test
    void buildsCardFromMultiStepJourneyComparison() {
        JourneyResult before = new JourneyResult(
                "Browse -> Reserve", "http://127.0.0.1:8080", 20, 5000,
                100, 0, 0.0, 420.0, 400.0, 750.0, 820.0, 20.0, 200, 40.0,
                List.of(new JourneyResult.StepMetrics("GET /catalog", "GET", "/catalog", 100, 0, 0.0, 100, 90, 150, 180, 20.0),
                        new JourneyResult.StepMetrics("POST /reserve", "POST", "/reserve", 100, 0, 0.0, 320, 310, 600, 640, 20.0)));
        JourneyResult after = new JourneyResult(
                "Browse -> Reserve", "http://127.0.0.1:8080", 20, 5000,
                300, 0, 0.0, 120.0, 110.0, 210.0, 250.0, 60.0, 600, 120.0,
                List.of(new JourneyResult.StepMetrics("GET /catalog", "GET", "/catalog", 300, 0, 0.0, 40, 38, 60, 75, 60.0),
                        new JourneyResult.StepMetrics("POST /reserve", "POST", "/reserve", 300, 0, 0.0, 80, 72, 150, 175, 60.0)));

        PrProofCard.Input in = PrProofCard.fromJourneyComparison("branch fix/journey-index", before, after, 500, 12, 12);
        PrProofCard.Card card = PrProofCard.generate(in);
        assertEquals("PROVEN", card.verdict());
        assertTrue(card.improvementPct() > 70.0);
        assertTrue(card.markdown().contains("Journey: Browse -> Reserve (2 steps)"));
    }
}
