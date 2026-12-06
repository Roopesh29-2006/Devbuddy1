package com.proofix.agent.rate;

import com.proofix.agent.setup.DevBuddyConfig;
import com.proofix.agent.setup.PagePlan;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.Capacity;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;
import com.proofix.runner.angio.RequestAuth;
import com.proofix.runner.angio.VerifiedTarget;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The one rate test engine, shared by {@code devbuddy test} and the chat's {@code run_rate_test}: the planned pages
 * at doubling request rates up to the target rate ({@link RateStepUp}), the knee, and the measured or predicted
 * answer at the target ({@link Capacity}). Everything is computed here, in code; nothing comes from the model.
 */
public final class RateTest {
    private RateTest() {}

    /** What a run needs; {@code warmup} is not counted. */
    public record Inputs(DevBuddyConfig config, VerifiedTarget target, RequestAuth auth, PagePlan.Plan plan, Duration warmup) {}

    /** A finished run. */
    public record Result(Inputs inputs, RateStepUp.Plan plan, RateLoadGenerator.Caps caps, RateStepUp.Outcome outcome,
                         Capacity.Prediction atTarget, Verdict verdict, Instant startedAt) {}

    /** DevBuddy's answer to "can the app handle the target?", computed from the numbers. */
    public record Verdict(Answer answer, Capacity.Label label, String text) {}

    public enum Answer { YES, NO, PROBABLY_YES, PROBABLY_NOT, UNCLEAR, UNKNOWN, INCONCLUSIVE }

    /** What to do after an inconclusive run (verdict, console and report). */
    public static final String WHAT_TO_DO = "To get an answer: close other apps on this computer and run the test again, or use "
            + "remote mode (the app on another machine, such as a staging server, and DevBuddy on this one).";

    /** Requests per second the pages are sent, step by step, and the caps. */
    public static RateStepUp.Plan plan(DevBuddyConfig c, Duration warmup) {
        DevBuddyConfig.Load l = c.load();
        return new RateStepUp.Plan(l.startRate(), l.targetRate(), l.maxRequestsPerSecond(), Duration.ofSeconds(l.secondsPerLevel()),
                Duration.ofMinutes(l.maxTotalMinutes()), warmup);
    }

    public static RateLoadGenerator.Caps caps(DevBuddyConfig c) {
        DevBuddyConfig.Load l = c.load();
        return new RateLoadGenerator.Caps(l.maxRequestsPerSecond(), Duration.ofSeconds(l.maxSecondsPerLevel()), l.stopErrorRate(),
                l.stopErrorSeconds());
    }

    /** The longest it can take: warm-up, every planned level and one re-run after a cool-down (it usually stops earlier). */
    public static Duration estimate(DevBuddyConfig c, Duration warmup) {
        RateStepUp.Plan p = plan(c, warmup);
        int levels = RateStepUp.ladder(p.startRate(), p.targetRate(), p.maxRate()).size()
                + RateStepUp.headroomRates(p.targetRate(), p.headroom(), p.maxRate()).size();
        Duration all = warmup.plus(p.perLevel().plusSeconds(2).multipliedBy(levels + 1)).plus(p.coolDown());
        return all.compareTo(p.maxTotal()) > 0 ? p.maxTotal() : all;
    }

    public static List<RateLoadGenerator.Page> pages(Inputs in) throws AngioException {
        List<RateLoadGenerator.Page> out = new ArrayList<>();
        for (PagePlan.Planned p : in.plan().pages()) {
            out.add(RateLoadGenerator.Page.of(in.target(), p.page(), p.method(), p.paths(), p.body(), "application/json"));
        }
        if (out.isEmpty()) throw new AngioException("no page can be tested (see the skipped pages and pages.* in devbuddy.yml)");
        return out;
    }

    /**
     * Real ids (pages.discoverIds): reads the app's pages with {@code fetch} and sends each page with path variables to the
     * ids found, in turn. Prints counts only, never an id. Unchanged when off or nothing has a path variable.
     */
    public static Inputs withIds(Inputs in, com.proofix.agent.setup.IdDiscovery.Fetch fetch, java.io.PrintStream out) {
        if (!in.config().pages().discoverIds()) return in;
        com.proofix.agent.setup.IdDiscovery.Result r = com.proofix.agent.setup.IdDiscovery.discover(in.plan(), fetch);
        if (r.reads() == 0) return in;
        out.println("Real ids: read " + r.reads() + (r.reads() == 1 ? " page" : " pages") + " of your app (GET only); "
                + (r.found() == 0 ? "no ids found, so the sample values are used"
                : "ids found for " + r.found() + (r.found() == 1 ? " page" : " pages")
                + (r.revived() == 0 ? "" : " (" + r.revived() + " of them skipped before)")) + ".");
        return new Inputs(in.config(), in.target(), in.auth(), r.plan(), in.warmup());
    }

    public static Result run(Inputs in, RateLoadGenerator gen, RateStepUp.Listener listener) throws AngioException {
        Instant started = Instant.now();
        RateStepUp.Plan plan = plan(in.config(), in.warmup());
        RateLoadGenerator.Caps caps = caps(in.config());
        RateStepUp.Outcome o = RateStepUp.run(gen, pages(in), plan, caps, listener);
        Capacity.Prediction p = Capacity.predict(o.levels(), in.config().load().targetRate(), o.targetMeasured());
        return new Result(in, plan, caps, o, p, verdict(o, p, in.config().load().targetP95Ms(), in.config().load().goalSource()), started);
    }

    /**
     * The answer, from the measured target level when there is one, else from the prediction:
     * handled = errors at most 1% and the slowest 5% within the goal.
     */
    public static Verdict verdict(RateStepUp.Outcome o, Capacity.Prediction p, int goalMs) {
        return verdict(o, p, goalMs, null);
    }

    /** {@code goalSource}: where the goal came from (null: not said), shown next to it. */
    public static Verdict verdict(RateStepUp.Outcome o, Capacity.Prediction p, int goalMs, String goalSource) {
        String goal = Fmt.ms(goalMs) + (goalSource == null ? "" : " (" + goalSource + ")");
        if (o.inconclusive()) {
            RateStepUp.Recheck c = o.recheck();
            return new Verdict(Answer.INCONCLUSIVE, Capacity.Label.MEASURED, String.format(java.util.Locale.ROOT,
                    "Inconclusive: at %s requests per second %s. This is not a measured breaking point of the app. %s",
                    Fmt.rate(c.rate()), c.why(), WHAT_TO_DO));
        }
        if (o.knee() != null && o.recheck() != null && o.recheck().confirmed()) {
            RateLoadGenerator.LevelResult l = o.levels().get(o.knee().index());
            if (l.collapsed() && l.offeredRate() < p.targetRate()) {
                return new Verdict(Answer.NO, Capacity.Label.MEASURED, String.format(java.util.Locale.ROOT,
                        "No (MEASURED): at %s requests per second, below the target of %s, only %s per second were answered, with %s errors (%s).",
                        Fmt.rate(l.offeredRate()), Fmt.rate(p.targetRate()), Fmt.rate(l.throughput()), Fmt.pct(l.errorShare()), o.recheck().why()));
            }
        }
        if (p.label() == Capacity.Label.MEASURED && p.measuredLevel() != null) {
            RateLoadGenerator.LevelResult l = o.levels().get(p.measuredLevel());
            double p95 = l.p95Nanos() / 1e6;
            boolean ok = l.errorShare() <= RateStepUp.ERROR_SHARE && p95 <= goalMs;
            String text = String.format(java.util.Locale.ROOT,
                    "%s (MEASURED): at %s requests per second the slowest 5%% took %s with %s errors; goal: %s.",
                    ok ? "Yes" : "No", Fmt.rate(l.offeredRate()), Fmt.ms(p95), Fmt.pct(l.errorShare()), goal);
            return new Verdict(ok ? Answer.YES : Answer.NO, Capacity.Label.MEASURED, text);
        }
        if (p.fit() == null) {
            return new Verdict(Answer.UNKNOWN, Capacity.Label.PREDICTED,
                    "Unknown: too few usable levels were measured to predict the target (" + String.join("; ", p.why()) + ").");
        }
        String conf = p.confidence().name().toLowerCase(java.util.Locale.ROOT) + " confidence";
        if (p.overCapacity()) {
            return new Verdict(Answer.PROBABLY_NOT, Capacity.Label.PREDICTED, String.format(java.util.Locale.ROOT,
                    "Probably not (PREDICTED, %s): the predicted capacity is %s requests per second, below the target of %s.",
                    conf, Fmt.range(p.capacity()), Fmt.rate(p.targetRate())));
        }
        Capacity.Range r = p.p95AtTargetMs();
        double err = p.errorShareAtTarget() == null ? 0 : p.errorShareAtTarget();
        if (r.high() <= goalMs && err <= RateStepUp.ERROR_SHARE) {
            return new Verdict(Answer.PROBABLY_YES, Capacity.Label.PREDICTED, String.format(java.util.Locale.ROOT,
                    "Probably yes (PREDICTED, %s): at %s requests per second the slowest 5%% is predicted at %s (range %s), within the goal of %s.",
                    conf, Fmt.rate(p.targetRate()), Fmt.ms(r.value()), Fmt.msRange(r), goal));
        }
        if (r.low() > goalMs || err > RateStepUp.ERROR_SHARE) {
            return new Verdict(Answer.PROBABLY_NOT, Capacity.Label.PREDICTED, String.format(java.util.Locale.ROOT,
                    "Probably not (PREDICTED, %s): at %s requests per second the slowest 5%% is predicted at %s (range %s), over the goal of %s.",
                    conf, Fmt.rate(p.targetRate()), Fmt.ms(r.value()), Fmt.msRange(r), goal));
        }
        return new Verdict(Answer.UNCLEAR, Capacity.Label.PREDICTED, String.format(java.util.Locale.ROOT,
                "Unclear (PREDICTED, %s): the predicted slowest 5%% at %s requests per second is %s, a range that spans the goal of %s.",
                conf, Fmt.rate(p.targetRate()), Fmt.msRange(r), goal));
    }
}
