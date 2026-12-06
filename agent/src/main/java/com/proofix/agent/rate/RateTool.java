package com.proofix.agent.rate;

import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.ToolException;
import com.proofix.runner.angio.AngioException;
import com.proofix.runner.angio.RateLoadGenerator;
import com.proofix.runner.angio.RateStepUp;

import java.io.PrintStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code run_rate_test()}: the rate test of devbuddy.yml (its pages, target users, think time and caps), the same
 * engine as {@code devbuddy test}. In this order, in our code: the budget, the person's yes, the test, the knee, and
 * the measured or predicted answer at the target. The model chooses nothing but whether to run it.
 */
public final class RateTool extends AgentTool {

    /** Builds a run's inputs (logs in, plans pages) only when the test is about to run. */
    public interface Prepare {
        RateTest.Inputs inputs() throws AngioException;
    }

    /** Where a finished run goes besides the model (the report). */
    public interface Sink {
        void finished(RateTest.Result result);
    }

    private final Prepare prepare;
    private final com.proofix.agent.setup.DevBuddyConfig config;
    private final Budget budget;
    private final Approver approver;
    private final RateLoadGenerator generator;
    private final PrintStream out;
    private final Sink sink;
    private final Duration warmup;

    public RateTool(com.proofix.agent.setup.DevBuddyConfig config, Prepare prepare, Budget budget, Approver approver,
                    RateLoadGenerator generator, PrintStream out, Sink sink, Duration warmup) {
        super("run_rate_test", "Runs the rate test set up in devbuddy.yml: the listed pages at doubling request rates (requests "
                + "per second) up to the target rate (target users divided by seconds between clicks), stopping at the target, "
                + "one level past the breaking point, or a safety cap. The person is asked first and may say no. It counts "
                + "toward the chat's budget of " + Budget.MAX_TESTS + " tests. The result has MEASURED levels, the knee, and "
                + "atTarget: MEASURED when the target rate was run, else PREDICTED with a confidence and a range. Never "
                + "present a PREDICTED number as measured: say it is predicted. Levels with limitedByTestMachine are the test "
                + "machine's limit, not the app's.");
        this.config = config;
        this.prepare = prepare;
        this.budget = budget;
        this.approver = approver;
        this.generator = generator;
        this.out = out;
        this.sink = sink;
        this.warmup = warmup;
    }

    @Override
    public List<Param> params() {
        return List.of();
    }

    @Override
    protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
        Duration estimate = RateTest.estimate(config, warmup);
        String refusal = budget.refusal(estimate);
        if (refusal != null) {
            return Map.of("ran", false, "refused", refusal,
                    "note", "No more load tests in this chat. Report with what is known and list what is still unknown.");
        }
        RateTest.Inputs in;
        try {
            in = prepare.inputs();
        } catch (AngioException e) {
            throw new ToolException("not run: " + e.getMessage());
        }
        RateStepUp.Plan plan = RateTest.plan(config, warmup);
        List<Integer> rates = RateStepUp.ladder(plan.startRate(), plan.targetRate(), plan.maxRate());
        List<String> pages = in.plan().pages().stream().map(p -> p.page()).toList();
        if (pages.isEmpty()) throw new ToolException("not run: no page can be tested (see pages.* in devbuddy.yml)");
        List<Integer> headroom = RateStepUp.headroomRates(plan.targetRate(), plan.headroom(), plan.maxRate());
        if (!approver.approve(new Approver.RateProposal(pages, rates, config.load().secondsPerLevel(), estimate, in.plan().warnings(), headroom))) {
            Map<String, Object> no = new LinkedHashMap<>();
            no.put("ran", false);
            no.put("approved", false);
            no.put("note", "The person said no to this test. Continue without it, or say what cannot be known without it.");
            return no;
        }
        out.println(config.load().explain());
        budget.start();
        RateTest.Result r;
        try {
            RateTest.Inputs used = RateTest.withIds(in, com.proofix.agent.setup.IdDiscovery.http(in.target(), in.auth()), out);
            r = RateTest.run(used, generator != null ? generator : new RateLoadGenerator(in.auth()), new ConsoleProgress(out));
        } catch (AngioException e) {
            throw new ToolException("the test stopped: " + e.getMessage());
        } finally {
            budget.finish();
        }
        if (sink != null) sink.finished(r);
        out.println(r.verdict().text());
        return RateJson.of(r);
    }
}
