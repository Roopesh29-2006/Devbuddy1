package com.proofix.agent.report;

import com.proofix.agent.TestMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.proofix.agent.report.Reports.claim;
import static com.proofix.agent.report.Reports.mapRef;
import static com.proofix.agent.report.Reports.nodeRef;
import static com.proofix.agent.report.Reports.runRef;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportValidatorTest {

    @TempDir
    Path tmp;

    private ReportValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        validator = new ReportValidator(TestMap.writeWithRun(tmp.resolve("map.rl")));
    }

    @Test
    void bothShapesWithRealReferencesPass() throws Exception {
        ReportValidator.Result p = validator.check(Reports.problem());
        assertEquals(List.of(), p.problems());
        assertEquals(List.of(), p.issues());
        assertTrue(p.ok());
        ReportValidator.Result h = validator.check(Reports.healthy());
        assertEquals(List.of(), h.problems());
        assertEquals(List.of(), h.issues());
    }

    @Test
    void unknownReferencesAreRejected() throws Exception {
        Map<String, Object> a = Reports.problem();
        a.put("evidence", List.of(
                claim("a", Map.of("runId", "20990101-000000-000000", "metric", "p95Ms")),
                claim("b", runRef("p99Ms", null)),
                claim("c", mapRef("Method:shop.Nope.never()")),
                claim("d", nodeRef(TestMap.CART_VIEW, "selfShare", null)),
                claim("e", runRef("selfShare", null)),
                claim("f", nodeRef(TestMap.REPO, "p95Ms", null)),
                claim("g", runRef("poolSize", null))));
        assertEquals(List.of(
                "run 20990101-000000-000000 is not a saved run",
                "run " + TestMap.RUN + " metric p99Ms is not a known metric",
                "node Method:shop.Nope.never() is not on the code map",
                "node " + TestMap.CART_VIEW + " was not measured in run " + TestMap.RUN,
                "run " + TestMap.RUN + " metric selfShare belongs to a step, database or pool: give its node too",
                "run " + TestMap.RUN + " metric p95Ms belongs to the whole run: leave the node out",
                "run " + TestMap.RUN + " metric poolSize was not recorded in that run"),
                validator.check(a).issues().stream().map(ReportValidator.Issue::reason).toList());
    }

    @Test
    void shapeRulesAreChecked() throws Exception {
        Map<String, Object> a = new HashMap<>(Reports.problem());
        a.remove("proposedFix");
        Map<String, Object> rc = new HashMap<>(claim("why", mapRef(TestMap.POOL)));
        rc.put("status", "sure");
        a.put("rootCause", rc);
        a.put("problem", Map.of("text", "no evidence", "evidence", List.of()));
        assertEquals(List.of(
                "problem needs at least one evidence reference (a runId + metric, or a node id)",
                "rootCause.status must be \"measured\" or \"hypothesis\"",
                "proposedFix is required"), validator.check(a).problems());

        assertEquals(List.of("shape must be \"problem\" or \"healthy\"", "page is required", "evidence needs at least one entry"),
                validator.check(Map.of()).problems());
    }

    @Test
    void aHealthyVerdictNeverClaimsPerfectionAndEachReasonHasNumbers() throws Exception {
        Map<String, Object> a = Reports.healthy();
        a.put("verdict", claim("Checkout is perfect.", runRef("users", 50)));
        a.put("whyItHoldsUp", List.of(claim("The map shows one database.", mapRef(TestMap.POSTGRES))));
        a.remove("limits");
        assertEquals(List.of(
                "limits needs at least one entry",
                "the verdict must not claim perfection: say what held up and up to what load (e.g. \"No problem found up to 100 users\")"),
                validator.check(a).problems());
        assertEquals(List.of("whyItHoldsUp[0]: needs a measured number (a runId + metric reference)"),
                validator.check(a).issues().stream().map(ReportValidator.Issue::message).toList());
    }

    @Test
    void aRateLimitedRunAddsTheLimitIfTheModelLeftItOut() throws Exception {
        ReportValidator.Result r = validator.check(Reports.healthy()); // TestMap's run has 812 rate-limited answers
        assertEquals(List.of("not tested above 50 users", "other pages not tested", "tested with the rate limiter on"),
                r.report().limits());
        assertEquals(List.of("added \"tested with the rate limiter on\" to the limits (a cited run was rate-limited)"), r.notes());

        Map<String, Object> a = Reports.healthy();
        a.put("limits", List.of("Tested with the rate limiter on (from 50 users)"));
        assertEquals(List.of(), validator.check(a).notes(), "not added twice");
    }

    @Test
    void aReportCitingOnlyTheMapAddsNoRateLimit() throws Exception {
        Map<String, Object> a = Reports.problem();
        a.put("problem", claim("x", mapRef(TestMap.SERVICE)));
        a.put("rootCause", Map.of("text", "y", "evidence", List.of(mapRef(TestMap.POOL)), "status", "hypothesis"));
        a.put("evidence", List.of(claim("z", mapRef(TestMap.REPO))));
        a.put("proof", List.of(claim("w", mapRef(TestMap.POSTGRES))));
        assertEquals(List.of(), validator.check(a).notes());
    }
}
