package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Both shapes render as plain text with readable names; raw node keys never reach the reader. */
class ReportRendererTest {

    @TempDir
    Path tmp;

    private ReportValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        validator = new ReportValidator(TestMap.writeWithRun(tmp.resolve("map.rl")));
    }

    static final String RUN = TestMap.RUN;

    @Test
    void theProblemShape() throws Exception {
        ReportValidator.Result checked = validator.check(Reports.problem());
        String text = ReportRenderer.render(checked.report(), new ReportRenderer.Context(null, false, List.of(), checked.downgraded()));
        assertEquals("""
                ============================================================
                Problem found - POST /checkout
                ============================================================
                Problem
                  At 50 users checkout averages 420 ms and the slowest 5%% take 499 ms.
                  [evidence: avgMs = 420 in run %1$s; p95Ms = 499 in run %1$s]

                Root cause (hypothesis)
                  Checkouts wait for a free database connection: 80%% of the time.
                  [evidence: selfShare of the database connection pool = 0.8 in run %1$s]
                  (DevBuddy changed this from measured to hypothesis: no 'possible cause' finding supports it.)

                Evidence
                  - CartItemRepository.findById runs 50 times per checkout.
                    [evidence: callsPerRequest of CartItemRepository.findById = 50 in run %1$s]
                  - Postgres takes 18%% of the time over 53 calls.
                    [evidence: selfShare of Postgres = 0.18 in run %1$s]

                Proposed fix (proposed, untested)
                  Load the cart items in one query in CheckoutService.checkout instead of one per item.
                  [evidence: CheckoutService.checkout (map)]

                Proof
                  Not yet tested - no before/after run of a fix.

                Limits of this test
                  - one page only
                  - loopback network
                  - tested with the rate limiter on

                Still unknown
                  - whether a bigger pool alone helps
                """.formatted(RUN), text);
        assertNoRawKeys(text);
    }

    @Test
    void theHealthyShape() throws Exception {
        String text = ReportRenderer.render(validator.check(Reports.healthy()).report(), List.of());
        assertEquals("""
                ============================================================
                No problem found - POST /checkout
                ============================================================
                Verdict
                  No problem found up to 50 users.
                  [evidence: users = 50 in run %1$s]

                Why it holds up
                  - 0 errors at 50 users.
                    [evidence: errors = 0 in run %1$s]
                  - The page's own time is under 1%%.
                    [evidence: selfShare of POST /checkout = 0.007 in run %1$s]

                Evidence
                  - Average 420 ms at 50 users.
                    [evidence: avgMs = 420 in run %1$s]

                Limits of this test
                  - not tested above 50 users
                  - other pages not tested
                  - tested with the rate limiter on

                Watch-outs
                  - The connection pool is the part closest to its limit.
                    [evidence: selfShare of the database connection pool = 0.8 in run %1$s; the database connection pool (map)]
                """.formatted(RUN), text);
        assertNoRawKeys(text);
    }

    @Test
    void anUnverifiedReportSaysSoAtTheTopWithReadableNames() {
        Report r = Report.parse(Reports.healthy(), new java.util.ArrayList<>());
        String text = ReportRenderer.render(r, List.of("node Method:shop.Nope.never() is not on the code map"));
        assertTrue(text.contains("UNVERIFIED: some evidence references could not be found on the map or in the saved runs:\n"
                + "  ! node Nope.never is not on the code map\n"), text);
        assertNoRawKeys(text);
    }

    static void assertNoRawKeys(String text) {
        for (String label : List.of("Method:", "Datastore:", "ConnectionPool:", "Endpoint:", "Setting:", "HikariCP")) {
            assertFalse(text.contains(label), label + " in:\n" + text);
        }
    }
}
