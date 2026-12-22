package com.proofix.agent.experiment;

import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import com.proofix.agent.app.AppController;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.Names;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.tools.ToolException;
import com.proofix.agent.verdict.StepUps;
import com.proofix.runner.graph.store.RunQueries;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code run_experiment(page, setting, value)}: tests a guess about a setting. In this order, all
 * in our code:
 * <ol>
 *   <li>checks: DevBuddy started the app (--app-start); the setting is on the allow-list and
 *       measurable ({@link Settings}; otherwise its reason); the value is allowed; the page has a fresh
 *       step-up in this chat (the baseline: its exact levels and seconds per level); the budget fits
 *       (one test and its measured time; restarts are not counted, but shown);</li>
 *   <li>the {@link Approver}, every time: a no costs nothing;</li>
 *   <li>restart the app with the value and wait until it is ready (not ready: restored, and reported
 *       as a result);</li>
 *   <li>the same step-up, progress lines starting with "Experiment:";</li>
 *   <li>always (finally): restart the app with the value it had, and say so; if that fails, one loud
 *       line tells the person to start the app themselves;</li>
 *   <li>baseline vs experiment ({@link Comparison}): per level, the classification and the summary.</li>
 * </ol>
 */
public final class ExperimentTool extends AgentTool {

    public static final String PREFIX = "Experiment: ";
    static final String NO_APP = "DevBuddy did not start your app (no --app-start), so it cannot restart it with another setting. "
            + "Start the chat with --app-start to run experiments.";

    private final Path graph;
    private final StepUps stepUps;
    private final Budget budget;
    private final Approver approver;
    private final StepUpTool stepUp;
    private final AppController app;
    private final Settings.Pool pool;
    private final Experiments experiments;
    private final com.proofix.agent.verdict.Target target;
    private final PrintStream out;
    private boolean restoreFailed;

    /** {@code app} and {@code pool} are null when DevBuddy did not start the app. */
    public ExperimentTool(Path graph, StepUps stepUps, Budget budget, Approver approver, StepUpTool stepUp, AppController app,
                          Settings.Pool pool, Experiments experiments, com.proofix.agent.verdict.Target target, PrintStream out) {
        super("run_experiment", "Tests a guess about a setting: DevBuddy restarts the app with the setting at the given "
                + "value, re-runs this chat's latest step-up of the page (the same levels and seconds), restarts the app "
                + "with its value from before, and compares the two tests in code. The person is asked first. It counts as "
                + "one test of the budget. Use it when the measurements cannot tell too few connections from too much work "
                + "per request. The result gives the classification (CAPACITY, QUEUE_MOVED, NO_EFFECT or INCONCLUSIVE) and "
                + "DevBuddy's summary; settings DevBuddy cannot measure are refused with the reason.");
        this.graph = graph;
        this.stepUps = stepUps;
        this.budget = budget;
        this.approver = approver;
        this.stepUp = stepUp;
        this.app = app;
        this.pool = pool;
        this.experiments = experiments;
        this.target = target;
        this.out = out;
    }

    @Override
    public List<Param> params() {
        return List.of(
                Param.of("page", Type.Known.STRING, "The page, for example \"POST /accounts\". It needs a step-up in this chat.", true),
                Param.schema("setting", Schema.builder().type(Type.Known.STRING).enum_(Settings.names().toArray(String[]::new)).build(),
                        "The setting to change.", true),
                Param.of("value", Type.Known.INTEGER, "The value to try, for example about 5 times the current one.", true));
    }

    private Map<String, Object> refused(String why) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ran", false);
        m.put("refused", why);
        m.put("note", "Tell the person this reason in plain words; do not retry it.");
        m.put("budget", budgetJson());
        return m;
    }

    @Override
    protected synchronized Map<String, Object> call(Map<String, Object> args) throws ToolException {
        Names.Page page = Names.page(string(args, "page", true));
        String settingName = string(args, "setting", true);
        Settings.Setting setting = Settings.byName(settingName);
        if (setting == null) throw new ToolException("setting must be one of: " + String.join(", ", Settings.names()));
        if (!setting.measurable()) return refused(setting.reason());
        if (app == null || pool == null) return refused(NO_APP);
        if (pool.how() == Settings.How.UNKNOWN) return refused(Settings.UNKNOWN_HOW);
        if (restoreFailed) return refused("the app could not be restarted after the last experiment; no more experiments in this chat");
        int value = integer(args, "value");
        String range = pool.rangeProblem(value);
        if (range != null) return refused(range);
        List<Map<?, ?>> baseline = stepUps.levels(page.toString());
        Integer seconds = stepUps.secondsPerLevel(page.toString());
        if (baseline == null || seconds == null) {
            return refused("run a fresh step-up of " + page + " first (run_stepup): the experiment repeats it with the same "
                    + "levels and seconds per level");
        }
        List<Integer> levels = new ArrayList<>();
        for (Map<?, ?> l : baseline) levels.add(((Number) l.get("users")).intValue());
        Duration estimate = StepUpTool.estimate(levels.size(), seconds);
        String budgetRefusal = budget.refusal(estimate);
        if (budgetRefusal != null) return refused(budgetRefusal);

        if (!approver.approve(new Approver.ExperimentProposal(setting.name(), value, pool.current(), levels, seconds, estimate))) {
            Map<String, Object> no = new LinkedHashMap<>();
            no.put("ran", false);
            no.put("approved", false);
            no.put("note", "The person said no to this experiment. Continue without it and say the setting is not tested.");
            no.put("budget", budgetJson());
            return no;
        }

        String now = setting.name() + " = " + value;
        String before = setting.name() + " = " + pool.current();
        Duration restarts = Duration.ZERO;
        Map<String, Object> test = null;
        String notStarted = null;
        boolean restored = false;
        // the page's answers with the value it has now, then with the experiment's value: a change makes it INCONCLUSIVE
        byte[] body = page.method().equals("GET") ? null : stepUp.body();
        com.proofix.agent.proof.AnswerCheck.Answers answersBefore =
                com.proofix.agent.proof.AnswerCheck.check(stepUp.baseUrl(), page.method(), page.path(), body);
        com.proofix.agent.proof.AnswerCheck.Answers answersWith = null;
        app.experiment(now);
        try {
            out.println(PREFIX + "restarting your app with " + now + "...");
            AppController.Started s = app.start(pool.with(value));
            restarts = restarts.plus(s.took());
            if (!s.ready()) {
                notStarted = s.why();
                out.println(PREFIX + "your app did not start with " + now + " (" + s.why() + ").");
            } else {
                out.println(PREFIX + "your app is ready with " + now + " (" + s.took().toSeconds() + " s); checking its answers...");
                answersWith = com.proofix.agent.proof.AnswerCheck.settled(stepUp.baseUrl(), page.method(), page.path(), body,
                        com.proofix.agent.proof.AnswerCheck.ignoredFromEnv(System.getenv()), com.proofix.agent.proof.AnswerCheck.SETTLE);
                test = stepUp.runFor(page.toString(), levels, seconds, PREFIX, "experiment");
            }
        } finally {
            AppController.Started r = app.start(pool.normal()); // always back to the value it had
            restarts = restarts.plus(r.took());
            app.experiment(null);
            restored = r.ready();
            if (restored) {
                out.println("Restored " + before + ", app is ready.");
            } else {
                restoreFailed = true;
                out.println("!!! DevBuddy could not restart your app with " + before + " (" + r.why() + "). Start it yourself "
                        + "the way you normally do, then continue the chat.");
            }
            out.println(PREFIX + "restarts took " + restarts.toSeconds() + " s (not counted toward the testing minutes).");
            out.flush();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("page", page.toString());
        result.put("setting", setting.name());
        result.put("value", value);
        result.put("current", pool.current());
        if (pool.assumed()) result.put("currentNote", "the code map does not give the pool size; DevBuddy assumed " + pool.current());
        result.put("restored", restored);
        result.put("restartSeconds", restarts.toSeconds());
        List<String> baselineIds = new ArrayList<>();
        for (Map<?, ?> l : baseline) if (l.get("runId") instanceof String id) baselineIds.add(id);
        result.put("baselineRunIds", baselineIds);
        if (notStarted != null) {
            result.put("ran", false);
            result.put("result", "the app did not start with " + now);
            result.put("why", notStarted);
            result.put("note", "This is a result, not a failure: tell the person the app did not start with that value.");
            result.put("budget", budgetJson());
            return result;
        }
        List<?> expLevels = (List<?>) test.get("levels");
        List<String> expIds = new ArrayList<>();
        for (Object o : expLevels) if (o instanceof Map<?, ?> l && l.get("runId") instanceof String id) expIds.add(id);
        @SuppressWarnings("unchecked")
        List<Map<?, ?>> exp = (List<Map<?, ?>>) (List<?>) expLevels;
        Comparison.Result c = Comparison.compare(baseline, exp, id -> hotspots(page, id),
                new Comparison.Change(setting.noun(), value, pool.current(), target.p95Ms()));
        result.put("ran", true);
        result.put("experimentRunIds", expIds);
        result.put("experimentLevels", expLevels);
        result.putAll(c.toJson());
        com.proofix.agent.proof.AnswerCheck.Diff answers = com.proofix.agent.proof.AnswerCheck.compare(answersBefore, answersWith);
        result.put("answersBefore", answersBefore.toJson());
        result.put("answersWith", answersWith.toJson());
        result.put("answersSame", answers.same());
        if (!answers.same()) { // its times measure different answers, not the setting's effect
            result.put("classification", Comparison.Kind.INCONCLUSIVE.name());
            result.put("summary", "Inconclusive: " + page + " answers " + answers.line().replaceFirst("^changed: ", "changed (")
                    + ") with " + now + ", so the two tests are not comparable.");
            result.remove("findings");
        }
        Experiments.Done done = Experiments.parse(result);
        if (done != null && done.finding() != null) result.put("findings", com.proofix.agent.findings.Finding.json(List.of(done.finding())));
        if (!answers.same()) result.remove("findings");
        result.put("note", "Report what the experiment showed using its summary. Never propose changing a setting unless an "
                + "experiment classified it CAPACITY.");
        result.put("budget", budgetJson());
        return result;
    }

    private Map<String, Object> hotspots(Names.Page page, String runId) {
        try {
            return RunQueries.hotspots(graph, page.method(), page.path(), runId);
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> budgetJson() {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("testsLeft", budget.testsLeft());
        b.put("secondsLeft", budget.timeLeft().toSeconds());
        return b;
    }
}
