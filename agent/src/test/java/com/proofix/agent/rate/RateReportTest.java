package com.proofix.agent.rate;

import com.proofix.agent.setup.DevBuddyConfig;
import com.proofix.agent.setup.PagePlan;
import com.proofix.runner.angio.Capacity;
import com.proofix.runner.angio.LatencyStats;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The coverage map never calls an unread area fine; the report is self-contained and tags every number. */
class RateReportTest {

    static RateLoadGenerator.LevelResult level(double rate, double thr, double meanMs, double p95Ms, double errShare, boolean limited) {
        long sent = Math.round(rate * 60);
        long err = Math.round(sent * errShare);
        long ns = (long) (meanMs * 1e6);
        return new RateLoadGenerator.LevelResult(rate, sent, sent, sent, sent - err, 0, 0,
                Map.of("timeout", 0L, "4xx", 0L, "5xx", err, "connection", 0L), Map.of(), rate, thr, thr * (1 - errShare), ns, ns,
                (long) (p95Ms * 1e6), (long) (p95Ms * 1.5e6), (long) (p95Ms * 2e6),
                List.of(new RateLoadGenerator.PageResult("GET /accounts", sent, sent - err, err, new LatencyStats(sent, ns, ns, (long) (p95Ms * 1e6), ns))),
                new RateLoadGenerator.Health(1, 2, 0.1, 0.3, 0, limited, limited ? "the test machine sent late" : null), null, 60_000_000_000L, 0);
    }

    static List<RateLoadGenerator.LevelResult> levels() {
        return List.of(level(25, 25, 20, 40, 0, false), level(50, 50, 21, 42, 0, false), level(100, 99, 25, 50, 0, false),
                level(200, 180, 60, 140, 0.002, false), level(400, 210, 900, 2400, 0.03, false));
    }

    static RateTest.Result result(List<RateLoadGenerator.LevelResult> ls, RateStepUp.Knee knee) throws Exception {
        DevBuddyConfig c = DevBuddyConfig.parse("target: {mode: attach, port: 8080}\nready: {healthUrl: /health}\n"
                + "load: {targetUsers: 10000, secondsBetweenClicks: 10, startRate: 25}\n");
        RateStepUp.Outcome o = new RateStepUp.Outcome(ls, knee, "one level past the breaking point", false, List.of(800, 1000), Duration.ofMinutes(5));
        Capacity.Prediction p = Capacity.predict(ls, 1000, false);
        RateTest.Inputs in = new RateTest.Inputs(c, VerifiedTarget.loopback("http://127.0.0.1:8080"), RequestAuth.none(),
                new PagePlan.Plan(List.of(new PagePlan.Planned("GET /accounts", "GET", "/accounts", null, false)),
                        List.of(new PagePlan.Skipped("GET /accounts/{id}", "no sample value for {id}")), List.of()), Duration.ZERO);
        return new RateTest.Result(in, RateTest.plan(c, Duration.ZERO), RateTest.caps(c), o, p, RateTest.verdict(o, p, 1000),
                Instant.parse("2026-12-06T10:00:00Z"));
    }

    static Signals.Series flat(String name, int levels, double v) {
        List<Signals.Sample> s = new ArrayList<>();
        for (int i = 0; i < levels; i++) s.add(new Signals.Sample(i * 1000L, i, v));
        return new Signals.Series(name, s);
    }

    @Test
    void unreadAreasAreNotCheckedAndAWaitingPoolIsASettingNotTheServer() throws Exception {
        RateTest.Result r = result(levels(), new RateStepUp.Knee(3, 200, "p95 more than doubled"));
        CoverageMap.Result none = CoverageMap.build(r.outcome(), Signals.none("Actuator metrics are not exposed", null), false);
        assertTrue(none.areas().stream().filter(a -> !a.name().equals(CoverageMap.ERRORS))
                .allMatch(a -> a.status() == CoverageMap.Status.NOT_CHECKED), none.areas().toString());
        assertEquals("NONE", none.bottleneck().kind());

        Signals s = new Signals(Map.of("hikaricp.connections.pending", flat("p", 5, 12), "hikaricp.connections.active", flat("a", 5, 10),
                "hikaricp.connections.max", flat("m", 5, 10), "process.cpu.usage", flat("c", 5, 0.35)), null, null, null);
        CoverageMap.Result cov = CoverageMap.build(r.outcome(), s, false);
        CoverageMap.Area pool = cov.areas().get(0);
        assertEquals(CoverageMap.Status.PROBLEM, pool.status());
        assertTrue(pool.evidence().contains("up to 12 requests waited") && pool.evidence().contains("10 of 10"), pool.evidence());
        assertEquals(CoverageMap.Status.FINE, cov.areas().stream().filter(a -> a.name().equals(CoverageMap.CPU)).findFirst().orElseThrow().status());
        assertEquals("SETTING", cov.bottleneck().kind());
        assertTrue(cov.bottleneck().advice().startsWith("A bigger server will not move this limit"));
    }

    @Test
    void theReportIsSelfContainedAndTagsPredictedNumbers() throws Exception {
        RateTest.Result r = result(levels(), new RateStepUp.Knee(3, 200, "p95 more than doubled"));
        CoverageMap.Result cov = CoverageMap.build(r.outcome(), Signals.none(null, null), false);
        String html = HtmlReport.render(r, cov, new HtmlReport.Safety("attach", null, List.of(), "none", List.of()), ZoneOffset.UTC);
        assertFalse(html.contains("<script") || html.contains("http://") || html.contains("https://") || html.contains("url("));
        assertEquals(Capacity.Label.PREDICTED, r.atTarget().label());
        assertTrue(html.contains("<span class=\"tag predicted\">PREDICTED</span>"));
        assertTrue(html.contains("Predicted capacity"));
        assertTrue(html.contains("10,000 people"), html);
        assertTrue(html.contains("GET /accounts/{id}: no sample value for {id}"));
        assertTrue(html.contains("&#x2796; not checked"));
        assertTrue(html.contains("<svg"));
        assertFalse(html.contains("Limited by the test machine"));
    }

    static RateTest.Result scripted(String load, RateLoadGenerator.LevelResult... results) throws Exception {
        DevBuddyConfig c = DevBuddyConfig.parse("target: {mode: attach, port: 8080}\nready: {healthUrl: /health}\nload: " + load + "\n");
        RateStepUp.Outcome o = RateVerdictTest.run(c.load().startRate(), c.load().targetRate(), results);
        Capacity.Prediction p = Capacity.predict(o.levels(), c.load().targetRate(), o.targetMeasured());
        RateTest.Inputs in = new RateTest.Inputs(c, VerifiedTarget.loopback("http://127.0.0.1:8080"), RequestAuth.none(),
                new PagePlan.Plan(List.of(new PagePlan.Planned("GET /accounts", "GET", "/accounts", null, false)),
                        List.of(new PagePlan.Skipped("GET /accounts/{id}", "no sample value for {id}")), List.of()), Duration.ZERO);
        return new RateTest.Result(in, RateTest.plan(c, Duration.ZERO), RateTest.caps(c), o, p,
                RateTest.verdict(o, p, c.load().targetP95Ms(), c.load().goalSource()), Instant.parse("2026-12-06T10:00:00Z"));
    }

    static String html(RateTest.Result r, CoverageMap.Result cov) {
        return HtmlReport.render(r, cov, new HtmlReport.Safety("local", null, List.of(), "none", List.of()), ZoneOffset.UTC);
    }

    @Test
    void aYesReportSaysRoomToSpareAndNothingToFix() throws Exception {
        RateTest.Result r = scripted("{targetUsers: 10000, secondsBetweenClicks: 10, startRate: 400}", level(400, 400, 12, 19, 0, false),
                level(800, 800, 12, 19, 0, false), level(1000, 1000, 12, 20, 0, false), level(1500, 1500, 12, 21, 0, false),
                level(2000, 2000, 12, 22, 0, false));
        assertEquals(RateTest.Answer.YES, r.verdict().answer(), r.verdict().text());
        CoverageMap.Result cov = CoverageMap.build(r.outcome(), Signals.none(null, null), false, true);
        assertTrue(cov.levelText().contains("1,000"), "judged at the target level, not the headroom: " + cov.levelText());
        String html = html(r, cov);
        assertTrue(html.contains("The app handled the target with room to spare: at 1,000 requests per second the slowest 5% took 20.0 ms"), html);
        assertTrue(html.contains("Nothing needs fixing at this load"), html);
        assertTrue(html.contains("<p class=\"sub\">Not checked: "), html);
        assertFalse(html.contains("the cause may be there"), html);
    }

    @Test
    void theHeadroomIsReportedAndItsLevelsTaggedMeasured() throws Exception {
        RateTest.Result r = scripted("{targetUsers: 10000, secondsBetweenClicks: 10, startRate: 400}", level(400, 400, 12, 19, 0, false),
                level(800, 800, 12, 19, 0, false), level(1000, 1000, 12, 20, 0, false), level(1500, 1500, 12, 21, 0, false),
                level(2000, 2000, 12, 22, 0, false));
        String html = html(r, CoverageMap.build(r.outcome(), Signals.none(null, null), false, true));
        assertTrue(html.contains("Headroom past the target: still fine at 2,000 requests per second (2.0x the target). "
                + "<span class=\"tag measured\">MEASURED</span>"), html);
        assertTrue(html.contains("headroom (past the target)"), html);
        assertEquals("FINE", ((Map<?, ?>) ((Map<?, ?>) RateJson.of(r).get("measured")).get("headroom")).get("result"));
        // limited by the test machine past the target: said, and the verdict at the target still stands
        RateTest.Result lim = scripted("{targetUsers: 10000, secondsBetweenClicks: 10, startRate: 400}", level(400, 400, 12, 19, 0, false),
                level(800, 800, 12, 19, 0, false), level(1000, 1000, 12, 20, 0, false), level(1500, 1300, 12, 40, 0, true));
        assertEquals(RateTest.Answer.YES, lim.verdict().answer());
        assertTrue(html(lim, CoverageMap.build(lim.outcome(), Signals.none(null, null), false, true))
                .contains("not measured above 1,000 requests per second: at 1,500 per second the test machine could not keep up"));
    }

    @Test
    void theSummaryStartsWithThePagesItIsBasedOn() throws Exception {
        RateTest.Result r = result(levels(), null);
        String html = html(r, CoverageMap.build(r.outcome(), Signals.none(null, null), false));
        assertTrue(html.contains("<h2>Summary</h2><p class=\"basis\">Based on 1 page tested (1 skipped, see below).</p>"), html);
    }

    @Test
    void theGoalSaysWhereItCameFrom() throws Exception {
        RateTest.Result def = scripted("{targetUsers: 1000, secondsBetweenClicks: 10, startRate: 50}", level(50, 50, 12, 19, 0, false),
                level(100, 100, 12, 20, 0, false), level(150, 150, 12, 20, 0, false), level(200, 200, 12, 20, 0, false));
        assertTrue(def.verdict().text().endsWith("goal: 1000 ms (default; change load.targetP95Ms in devbuddy.yml)."), def.verdict().text());
        RateTest.Result own = scripted("{targetUsers: 1000, secondsBetweenClicks: 10, startRate: 50, targetP95Ms: 700}", level(50, 50, 12, 19, 0, false),
                level(100, 100, 12, 20, 0, false), level(150, 150, 12, 20, 0, false), level(200, 200, 12, 20, 0, false));
        assertTrue(own.verdict().text().endsWith("goal: 700 ms (from devbuddy.yml)."), own.verdict().text());
    }

    @Test
    void theUsersAndClickRateAreTaggedAsAnAssumption() throws Exception {
        RateTest.Result r = result(levels(), null);
        String html = html(r, CoverageMap.build(r.outcome(), Signals.none(null, null), false));
        assertTrue(html.contains("(10,000 / 10). <span class=\"tag assumption\">ASSUMPTION</span> (change load.targetUsers and "
                + "load.secondsBetweenClicks in devbuddy.yml)"), html);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anInconclusiveRunSaysWhatToDoAndShowsBothRuns() throws Exception {
        List<RateLoadGenerator.LevelResult> ls = new ArrayList<>(levels().subList(0, 3));
        RateLoadGenerator.LevelResult fell = level(200, 60, 3000, 9000, 0.4, true);
        ls.add(fell);
        DevBuddyConfig c = DevBuddyConfig.parse("target: {mode: attach, port: 8080}\nready: {healthUrl: /health}\n"
                + "load: {targetUsers: 10000, secondsBetweenClicks: 10, startRate: 25}\n");
        RateStepUp.Outcome o = new RateStepUp.Outcome(ls, null, "the test machine was overloaded, so this level is inconclusive", false,
                List.of(400, 800, 1000), Duration.ofMinutes(5), RateStepUp.recheck(3, 200, fell, fell));
        Capacity.Prediction p = Capacity.predict(ls, 1000, false);
        RateTest.Inputs in = new RateTest.Inputs(c, VerifiedTarget.loopback("http://127.0.0.1:8080"), RequestAuth.none(),
                new PagePlan.Plan(List.of(new PagePlan.Planned("GET /accounts", "GET", "/accounts", null, false)), List.of(), List.of()), Duration.ZERO);
        RateTest.Result r = new RateTest.Result(in, RateTest.plan(c, Duration.ZERO), RateTest.caps(c), o, p, RateTest.verdict(o, p, 1000),
                Instant.parse("2026-12-06T10:00:00Z"));
        assertEquals(RateTest.Answer.INCONCLUSIVE, r.verdict().answer());
        CoverageMap.Result cov = CoverageMap.build(o, Signals.none(null, null), false);
        assertTrue(cov.bottleneck().advice().contains("inconclusive") && cov.bottleneck().advice().contains(RateTest.WHAT_TO_DO));
        String html = HtmlReport.render(r, cov, new HtmlReport.Safety("local", null, List.of(), "none", List.of()), ZoneOffset.UTC);
        assertTrue(html.contains("Inconclusive, what to do:"), html);
        assertTrue(html.contains("4 again"), "the re-run row");
        assertTrue(html.contains("Not measured: at 200 requests per second the test machine was overloaded"), html);
        Map<String, Object> json = RateJson.of(r);
        Map<String, Object> recheck = (Map<String, Object>) ((Map<String, Object>) json.get("measured")).get("recheck");
        assertEquals("TEST_MACHINE_OVERLOADED", recheck.get("result"));
        assertEquals(RateTest.WHAT_TO_DO, recheck.get("whatToDo"));
        assertTrue(recheck.containsKey("rerun"));
    }

    @Test
    void aMachineLimitedLevelPointsToRemoteMode() throws Exception {
        List<RateLoadGenerator.LevelResult> ls = new ArrayList<>(levels().subList(0, 3));
        ls.add(level(200, 150, 30, 60, 0, true));
        RateTest.Result r = result(ls, null);
        String html = HtmlReport.render(r, CoverageMap.build(r.outcome(), Signals.none(null, null), false),
                new HtmlReport.Safety("local", null, List.of("Java Flight Recorder on"), "none", List.of()), ZoneOffset.UTC);
        assertTrue(html.contains("Remote mode (the app on a staging server, DevBuddy on another machine) gives higher, more reliable numbers"));
        assertTrue(html.contains("Java Flight Recorder on"));
        assertEquals(2, CoverageMap.judgedLevel(r.outcome()));
    }
}
