package com.proofix.agent.text;

import com.proofix.agent.report.Report;
import com.proofix.agent.report.ReportRenderer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Numbers in claim and reply text, rounded for people (after the evidence guard checked them as written). */
class RoundForPeopleTest {

    @Test
    void millisecondsAreWholeExceptUnderOne() {
        assertEquals("the slowest 5% take 1137 ms", ForPeople.round("the slowest 5% take 1137.499 ms"));
        assertEquals("1138 milliseconds", ForPeople.round("1137.5 milliseconds"));
        assertEquals("0.4 ms and 0.0 ms", ForPeople.round("0.4 ms and 0.04 ms"));
        assertEquals("1,138 ms", ForPeople.round("1,137.6 ms"));
        assertEquals("420 ms", ForPeople.round("420 ms"));
    }

    @Test
    void percentagesGetOneDecimal() {
        assertEquals("89.7% of the time", ForPeople.round("89.73% of the time"));
        assertEquals("45% and 45.5 percent", ForPeople.round("45% and 45.52 percent"));
    }

    @Test
    void callCountsAreWholeFromTen() {
        assertEquals("about 53 database calls", ForPeople.round("about 52.6 database calls"));
        assertEquals("53 calls, 12 queries", ForPeople.round("52.6 calls, 12.4 queries"));
        assertEquals("2.5 calls per request", ForPeople.round("2.5 calls per request"));
    }

    @Test
    void otherNumbersNamesAndIdsAreLeftAsWritten() {
        String s = "run 20261126-201500-abcdef-users-100 with gemini-2.5-flash at 1.137 s, ratio 2.53, p95 of 12.5 users";
        assertEquals(s, ForPeople.round(s));
        assertEquals(null, ForPeople.round(null));
    }

    @Test
    void theReportShowsRoundedTextButExactEvidenceValues() {
        Report.Claim c = new Report.Claim("At 100 users the slowest 5% take 1137.499 ms and 89.73% is waiting.",
                List.of(new Report.Ref("r-users-100", "p95Ms", null, 1137.499)), null);
        Report r = new Report(1, Report.PROBLEM, "POST /x", c, c.withStatus("measured"), List.of(c), c, List.of(), null,
                List.of(), List.of("tested up to 100.25 ms"), List.of(), List.of());
        String text = ReportRenderer.render(r, List.of());
        assertTrue(text.contains("take 1137 ms and 89.7% is waiting."), text);
        assertTrue(text.contains("[evidence: p95Ms = 1137.499 in run r-users-100]"), text);
        assertTrue(text.contains("  - tested up to 100 ms"), text);
        assertTrue(!text.contains("1137.499 ms"), text);
    }
}
