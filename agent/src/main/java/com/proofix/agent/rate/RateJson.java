package com.proofix.agent.rate;

import com.proofix.agent.setup.PagePlan;
import com.proofix.runner.angio.Capacity;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A rate test as JSON for the model, the saved chat and the report. Every block carries {@code label}: the levels
 * are MEASURED; {@code atTarget} is MEASURED when the target rate was run, else PREDICTED (the evidence guard then
 * accepts its numbers only in a sentence that says they are predicted). No host, path or credential appears.
 */
public final class RateJson {
    private RateJson() {}

    public static Map<String, Object> of(RateTest.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ran", true);
        var l = r.inputs().config().load();
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("targetUsers", l.targetUsers());
        target.put("secondsBetweenClicks", l.secondsBetweenClicks());
        target.put("targetPerSecond", l.targetRate());
        target.put("goalP95Ms", l.targetP95Ms());
        target.put("goalSource", l.goalSource());
        target.put("usersAndClickRate", "ASSUMPTION: change load.targetUsers and load.secondsBetweenClicks in devbuddy.yml");
        target.put("explained", l.explain());
        out.put("target", target);
        out.put("verdict", Map.of("answer", r.verdict().answer().name(), "label", r.verdict().label().name(), "text", r.verdict().text()));

        Map<String, Object> measured = new LinkedHashMap<>();
        measured.put("label", Capacity.Label.MEASURED.name());
        List<Map<String, Object>> levels = new ArrayList<>();
        for (RateLoadGenerator.LevelResult lv : r.outcome().levels()) levels.add(level(lv));
        measured.put("levels", levels);
        if (r.outcome().knee() != null) {
            measured.put("knee", Map.of("atPerSecond", r.outcome().knee().rate(), "level", r.outcome().knee().index() + 1,
                    "reason", r.outcome().knee().reason()));
        } else {
            measured.put("knee", "none found in the measured levels");
            String slower = RateStepUp.gotSlower(r.outcome().levels());
            if (slower != null) measured.put("gotSlower", slower);
        }
        RateStepUp.Headroom hr = r.outcome().headroom();
        if (hr != null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", hr.kind() == RateStepUp.HeadroomKind.NOT_RUN ? "NOT_MEASURED" : Capacity.Label.MEASURED.name());
            m.put("result", hr.kind().name());
            m.put("text", hr.text());
            if (hr.kind() != RateStepUp.HeadroomKind.NOT_RUN) {
                m.put("fromLevel", hr.fromIndex() + 1);
                m.put("atPerSecond", hr.rate());
            }
            measured.put("headroom", m);
        }
        RateStepUp.Recheck c = r.outcome().recheck();
        if (c != null) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("level", c.index() + 1);
            m.put("atPerSecond", c.rate());
            m.put("result", c.confirmed() ? "CONFIRMED" : c.machine() ? "TEST_MACHINE_OVERLOADED" : "RUNS_DISAGREE");
            m.put("why", c.why());
            if (c.again() != null) m.put("rerun", level(c.again()));
            if (!c.confirmed()) m.put("whatToDo", RateTest.WHAT_TO_DO);
            measured.put("recheck", m);
        }
        measured.put("stoppedBecause", r.outcome().stoppedBecause() == null ? "all planned levels ran" : r.outcome().stoppedBecause());
        measured.put("notRunPerSecond", r.outcome().notRun());
        measured.put("testSeconds", r.outcome().took().toSeconds());
        out.put("measured", measured);
        out.put("atTarget", atTarget(r.atTarget()));

        List<String> pages = new ArrayList<>();
        for (PagePlan.Planned p : r.inputs().plan().pages()) pages.add(p.page());
        out.put("pagesTested", pages);
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (PagePlan.Skipped s : r.inputs().plan().skipped()) skipped.add(Map.of("page", s.page(), "why", s.reason()));
        out.put("pagesSkipped", skipped);
        out.put(com.proofix.agent.app.FullSpeed.FIELD, com.proofix.agent.app.FullSpeed.status());
        out.put("auth", r.inputs().auth().describe());
        out.put("mode", r.inputs().config().target().mode().name().toLowerCase(java.util.Locale.ROOT));
        return out;
    }

    static Map<String, Object> level(RateLoadGenerator.LevelResult lv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("offeredPerSecond", Fmt.r1(lv.offeredRate()));
        m.put("sentPerSecond", Fmt.r1(lv.sentRate()));
        m.put("throughputPerSecond", Fmt.r1(lv.throughput()));
        m.put("p50Ms", Fmt.r1(lv.p50Nanos() / 1e6));
        m.put("p95Ms", Fmt.r1(lv.p95Nanos() / 1e6));
        m.put("p99Ms", Fmt.r1(lv.p99Nanos() / 1e6));
        m.put("requests", lv.sent());
        m.put("errors", lv.errors());
        m.put("errorShare", Math.round(lv.errorShare() * 10000) / 10000.0);
        m.put("rateLimited", lv.rateLimited());
        m.put("limitedByTestMachine", lv.health().limited());
        if (lv.health().limited()) m.put("testMachineWhy", lv.health().why());
        m.put("schedulingLagP99Ms", Fmt.r1(lv.health().lagP99Ms()));
        if (lv.health().generatorCpu() >= 0) m.put("testToolCpuShare", Math.round(lv.health().generatorCpu() * 100) / 100.0);
        if (lv.health().systemCpu() >= 0) m.put("machineCpuShare", Math.round(lv.health().systemCpu() * 100) / 100.0);
        if (lv.stopReason() != null) m.put("stoppedBecause", lv.stopReason());
        List<Map<String, Object>> pages = new ArrayList<>();
        for (RateLoadGenerator.PageResult p : lv.pages()) {
            pages.add(Map.of("page", p.page(), "requests", p.sent(), "errors", p.errors(),
                    "p95Ms", Fmt.r1(p.latency().p95Nanos() / 1e6)));
        }
        m.put("pages", pages);
        return m;
    }

    static Map<String, Object> atTarget(Capacity.Prediction p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", p.label().name());
        m.put("targetPerSecond", Fmt.r1(p.targetRate()));
        if (p.label() == Capacity.Label.MEASURED) {
            m.put("note", "the target rate was measured; nothing is predicted");
            return m;
        }
        m.put("confidence", p.confidence().name());
        m.put("why", p.why());
        m.put("highestMeasuredPerSecond", Fmt.r1(p.highestMeasuredRate()));
        m.put("levelsUsed", p.pointsUsed());
        if (p.fit() == null) return m;
        if (p.capacity() != null) {
            m.put("capacityPerSecond", Fmt.r1(p.capacity().value()));
            m.put("capacityLowPerSecond", Fmt.r1(p.capacity().low()));
            m.put("capacityHighPerSecond", Double.isFinite(p.capacity().high()) ? Fmt.r1(p.capacity().high()) : "no limit in some fits");
        } else {
            m.put("capacityPerSecond", "no limit seen in the measured levels");
        }
        m.put("overCapacity", p.overCapacity());
        if (p.p95AtTargetMs() != null) {
            m.put("p95AtTargetMs", Fmt.r1(p.p95AtTargetMs().value()));
            m.put("p95AtTargetLowMs", Fmt.r1(p.p95AtTargetMs().low()));
            m.put("p95AtTargetHighMs", Double.isFinite(p.p95AtTargetMs().high()) ? Fmt.r1(p.p95AtTargetMs().high()) : "unbounded in some fits");
        } else {
            m.put("p95AtTarget", "unbounded: above capacity, requests queue up until they time out");
        }
        if (p.errorShareAtTarget() != null) m.put("errorShareAtTarget", Math.round(p.errorShareAtTarget() * 10000) / 10000.0);
        m.put("fit", Map.of("model", "Universal Scalability Law on concurrency (Little's law)",
                "sigmaContention", Math.round(p.fit().sigma() * 1e5) / 1e5, "kappaCoherency", Math.round(p.fit().kappa() * 1e7) / 1e7));
        return m;
    }
}
