package com.proofix.agent.proof;

import com.google.genai.types.Type;
import com.proofix.agent.Thresholds;
import com.proofix.agent.app.AppController;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.Names;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.tools.ToolException;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * {@code prove_fix(page, ref)}: proves a fix the person (or their own tools) committed on a branch, on
 * safe copies; DevBuddy never writes code. In this order, all in our code:
 * <ol>
 *   <li>checks: DevBuddy started the app (--app-start); the person's folder is clean; the ref is known and
 *       not the current commit ({@link Copies#check}); the copies can be started with their own settings;
 *       the page can be tested; the budget has two tests and their time;</li>
 *   <li>the change ({@link ChangeChecks}) and one question ({@link Approver.ProofProposal}); with
 *       {@code --prove} the command itself is the consent and the question is printed as a statement;</li>
 *   <li>two git worktrees ({@link Copies}): "before" = HEAD, "after" = the ref;</li>
 *   <li>the person's tests on before, then on after ({@link TestCommand}), when --test-cmd is given;</li>
 *   <li>stop the person's app; start before from its copy with its own config; the answer check
 *       ({@link AnswerCheck}); the step-up at this chat's levels and seconds (else the defaults); stop it;</li>
 *   <li>the same for after;</li>
 *   <li>always (finally): restart the person's own app (in a chat), then remove the copies;</li>
 *   <li>the verdict ({@link ProofVerdict}).</li>
 * </ol>
 * Progress lines start with {@value #PREFIX}. App starts, builds and the tests are not counted toward the
 * testing minutes; their times are said at the end.
 */
public final class ProveTool extends AgentTool {

    public static final String PREFIX = "Proof: ";
    static final String NO_APP = "DevBuddy did not start your app (no --app-start), so it cannot start your copies. "
            + "Start the chat with --app-start to prove a fix.";

    /**
     * What a proof needs from outside the chat: the person's folder, the DevBuddy data folder, the chat id (it
     * names the copies), the environment, the test command (or null), the clock, the app's base URL and body,
     * the shutdown hooks (Ctrl+C), whether to restart the person's own app afterwards (a chat) and whether
     * the command itself is the consent ({@code --prove}).
     */
    public record Setup(Path folder, Path dataRoot, String chatId, Map<String, String> env, TestCommand tests, Clock clock,
                        String baseUrl, byte[] body, Consumer<Thread> addHook, Consumer<Thread> removeHook, boolean restoreOriginal,
                        boolean commandIsConsent) {}

    private final StepUps stepUps;
    private final Budget budget;
    private final Approver approver;
    private final StepUpTool stepUp;
    private final AppController app;
    private final Settings.Pool pool;
    private final Target target;
    private final PrintStream out;
    private final Setup setup;
    private boolean restoreFailed;
    private volatile com.proofix.agent.ui.UiEvents events;

    /** The DevBuddy page (or null): told when a proof's copies exist, so it can name the two flows. */
    public void events(com.proofix.agent.ui.UiEvents e) {
        this.events = e;
    }

    /** {@code app}, {@code pool} and {@code setup} are null when DevBuddy did not start the app. */
    public ProveTool(StepUps stepUps, Budget budget, Approver approver, StepUpTool stepUp, AppController app, Settings.Pool pool,
                     Target target, PrintStream out, Setup setup) {
        super("prove_fix", "Proves a fix the person committed on a branch (or a commit): DevBuddy makes two safe copies of "
                + "their code (the current commit and the branch), runs their tests on both, starts the app from each copy, "
                + "checks the page answers the same way, runs the same step-up on both and compares them in code. The "
                + "person's folder is never changed and DevBuddy never writes code. The person is asked first. It counts as "
                + "two tests of the budget. The result gives DevBuddy's result (PROVEN, IMPROVED, NO REAL CHANGE, WORSE or "
                + "BROKE SOMETHING) and its lines.");
        this.stepUps = stepUps;
        this.budget = budget;
        this.approver = approver;
        this.stepUp = stepUp;
        this.app = app;
        this.pool = pool;
        this.target = target;
        this.out = out;
        this.setup = setup;
    }

    @Override
    public List<Param> params() {
        return List.of(
                Param.of("page", Type.Known.STRING, "The page the fix is for, for example \"POST /accounts\".", true),
                Param.of("ref", Type.Known.STRING, "The branch or commit with the fix, exactly as the person named it, for "
                        + "example \"fix/faster-page\".", true));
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
        String ref = string(args, "ref", true).strip();
        if (app == null || pool == null || setup == null) return refused(NO_APP);
        if (restoreFailed) return refused("your app could not be restarted after the last proof; no more proofs in this chat");

        Git git = new Git(setup.folder(), setup.dataRoot().resolve("worktrees").resolve(".no-hooks"), setup.env());
        Copies.Plan plan;
        ChangeChecks.Change change;
        try {
            plan = Copies.check(git, setup.folder(), ref);
            change = ChangeChecks.of(git.nameStatus(plan.before(), plan.after()), git.stat(plan.before(), plan.after()));
        } catch (Copies.Refused e) {
            return refused(e.getMessage());
        } catch (Git.GitException e) {
            return refused("DevBuddy could not read your repository: " + e.getMessage());
        }
        String problem = app.problem(pool.ownConfig(setup.folder()));
        if (problem != null) return refused(problem);

        List<Integer> levels = new ArrayList<>();
        Integer seconds = stepUps.secondsPerLevel(page.toString());
        List<Map<?, ?>> latest = stepUps.levels(page.toString());
        if (latest != null && seconds != null) {
            for (Map<?, ?> l : latest) levels.add(((Number) l.get("users")).intValue());
        } else {
            levels.addAll(Thresholds.PROOF_DEFAULT_LEVELS);
            seconds = Thresholds.PROOF_DEFAULT_SECONDS;
        }
        stepUp.check(page.toString(), levels, seconds); // the page is on the map, the levels within the caps
        Duration estimate = StepUpTool.estimate(levels.size(), seconds).multipliedBy(2);
        String budgetRefusal = budget.refusal(2, estimate);
        if (budgetRefusal != null) return refused(budgetRefusal);

        String what = what(ref, plan.after());
        Approver.ProofProposal proposal = new Approver.ProofProposal(what, plan.beforeShort(), change.summary(), change.flags(),
                setup.tests() != null, page.toString(), levels, seconds, estimate);
        if (setup.commandIsConsent()) {
            out.println(proposal.statement());
        } else if (!approver.approve(proposal)) {
            Map<String, Object> no = new LinkedHashMap<>();
            no.put("ran", false);
            no.put("approved", false);
            no.put("note", "The person said no to this proof. The fix is not proven; say so.");
            no.put("budget", budgetJson());
            return no;
        }
        return run(git, plan, change, page, what, levels, seconds);
    }

    /** "branch fix/x", or "commit 1a2b3c4" when the person named a commit id. */
    public static String what(String ref, String commit) {
        return ref.matches("[0-9a-f]{7,64}") && commit.startsWith(ref) ? "commit " + commit.substring(0, 7) : "branch " + ref;
    }

    private Map<String, Object> run(Git git, Copies.Plan plan, ChangeChecks.Change change, Names.Page page, String what,
                                    List<Integer> levels, int seconds) throws ToolException {
        Clock clock = setup.clock();
        Duration starts = Duration.ZERO;
        TestCommand.Result tb = null;
        TestCommand.Result ta = null;
        AnswerCheck.Answers ab = null;
        AnswerCheck.Answers aa = null;
        Map<String, Object> runBefore = null;
        Map<String, Object> runAfter = null;
        String stopped = null;
        String afterProblem = null;
        boolean restored = true;
        Copies copies = null;
        Thread hook = null;
        Path worktrees = setup.dataRoot().resolve("worktrees");
        try {
            try {
                copies = Copies.create(git, plan, worktrees, setup.chatId());
            } catch (Copies.Refused e) {
                return refused(e.getMessage());
            } catch (Git.GitException e) {
                return refused("DevBuddy could not make the copies: " + e.getMessage());
            }
            Copies made = copies;
            hook = new Thread(() -> {
                app.stop(); // the app holds files of its copy open
                made.close();
            }, "devbuddy-remove-copies");
            setup.addHook().accept(hook);
            java.util.Set<Path> givenBefore = JavaCode.committed(copies.beforeRoot());
            java.util.Set<Path> givenAfter = JavaCode.committed(copies.afterRoot());
            out.println(PREFIX + "made two copies of your code (" + Path.of("worktrees", setup.chatId() + "-before") + " and -after in "
                    + "the DevBuddy data folder).");
            if (events != null) {
                Map<String, Object> start = new LinkedHashMap<>();
                start.put("page", page.toString());
                start.put("what", what);
                start.put("before", plan.beforeShort());
                start.put("after", plan.afterShort());
                events.emit("proofStart", start);
            }

            if (setup.tests() != null) {
                Duration limit = setup.tests().limit();
                out.println(PREFIX + "running your tests on before (" + plan.beforeShort() + ")...");
                tb = setup.tests().run(copies.before(), copies.beforeRoot(), log("tests-before"));
                out.println(PREFIX + "your tests on before: " + tb.describe(limit) + " (" + tb.took().toSeconds() + " s).");
                if (!tb.finished()) {
                    stopped = "your tests on your current code " + tb.describe(limit) + ", so there is nothing to compare the fix with";
                } else {
                    out.println(PREFIX + "running your tests on after (" + plan.afterShort() + ")...");
                    ta = setup.tests().run(copies.after(), copies.afterRoot(), log("tests-after"));
                    out.println(PREFIX + "your tests on after: " + ta.describe(limit) + " (" + ta.took().toSeconds() + " s).");
                }
            }

            if (stopped == null) {
                app.proofCopy("a copy of your current code");
                out.println(PREFIX + "starting your app from before (" + plan.beforeShort() + ")...");
                AppController.Started s = app.start(pool.ownConfig(copies.before()));
                starts = starts.plus(s.took());
                if (!s.ready()) {
                    stopped = "your current code did not start from its copy (" + s.why() + ")";
                    out.println(PREFIX + stopped + ".");
                } else if ((stopped = foreignCode(copies.beforeRoot(), givenBefore, "before")) == null) {
                    out.println(PREFIX + "before is ready (" + s.took().toSeconds() + " s); checking its answers...");
                    ab = AnswerCheck.settled(setup.baseUrl(), page.method(), page.path(), page.method().equals("GET") ? null : setup.body(),
                            AnswerCheck.ignoredFromEnv(setup.env()), AnswerCheck.SETTLE);
                    if (ab.rejected()) {
                        stopped = page + " answered " + String.join(", ", ab.statuses()) + " on your current code, so its speed "
                                + "says nothing: check the request body, the login and the ids in the path";
                        out.println(PREFIX + stopped + ".");
                    }
                }
                if (stopped == null) {
                    runBefore = stepUp.runFor(page.toString(), levels, seconds, PREFIX + "before: ", "before");
                    app.stop();

                    app.proofCopy("a copy of " + what);
                    out.println(PREFIX + "starting your app from after (" + plan.afterShort() + ")...");
                    AppController.Started s2 = app.start(pool.ownConfig(copies.after()));
                    starts = starts.plus(s2.took());
                    if (!s2.ready()) {
                        afterProblem = "the app did not start from " + what + " (" + s2.why() + ")";
                        out.println(PREFIX + afterProblem + ".");
                    } else if ((stopped = foreignCode(copies.afterRoot(), givenAfter, "after")) == null) {
                        out.println(PREFIX + "after is ready (" + s2.took().toSeconds() + " s); checking its answers...");
                        aa = AnswerCheck.settled(setup.baseUrl(), page.method(), page.path(),
                                page.method().equals("GET") ? null : setup.body(), AnswerCheck.ignoredFromEnv(setup.env()), AnswerCheck.SETTLE);
                        runAfter = stepUp.runFor(page.toString(), levels, seconds, PREFIX + "after: ", "after");
                    }
                    app.stop();
                }
            }
        } finally {
            app.stop();
            app.proofCopy(null);
            if (setup.restoreOriginal()) {
                AppController.Started r = app.start(pool.normal()); // the person's own app, from their folder
                starts = starts.plus(r.took());
                restored = r.ready();
                if (restored) {
                    out.println("Restarted your app from your folder; it is ready.");
                } else {
                    restoreFailed = true;
                    out.println("!!! DevBuddy could not restart your app (" + r.why() + "). Start it yourself the way you "
                            + "normally do, then continue the chat.");
                }
            }
            if (copies != null) {
                copies.close();
                out.println(PREFIX + (copies.gone() ? "removed the two copies." : "could not remove every copy; see the worktrees "
                        + "folder in the DevBuddy data folder."));
            }
            if (hook != null) setup.removeHook().accept(hook);
            long testSeconds = (tb == null ? 0 : tb.took().toSeconds()) + (ta == null ? 0 : ta.took().toSeconds());
            out.println(PREFIX + "app starts took " + starts.toSeconds() + " s" + (setup.tests() == null ? "" : ", your tests "
                    + testSeconds + " s") + " (not counted toward the testing minutes).");
            out.flush();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("page", page.toString());
        result.put("ref", plan.ref());
        result.put("what", what);
        result.put("before", plan.beforeShort());
        result.put("after", plan.afterShort());
        result.put("change", change.toJson());
        Duration limit = setup.tests() == null ? Duration.ZERO : setup.tests().limit();
        if (tb != null) result.put("testsBefore", tb.toJson(limit));
        if (ta != null) result.put("testsAfter", ta.toJson(limit));
        if (setup.restoreOriginal()) result.put("restored", restored);
        if (stopped != null) {
            result.put("ran", false);
            result.put("result", "NOT RUN");
            result.put("why", stopped);
            result.put("note", (runBefore == null ? "The proof stopped before any load test (nothing was counted)." : "The proof stopped before the load test of the fix.")
                    + " Tell the person why; the fix is not proven.");
            result.put("budget", budgetJson());
            return result;
        }
        AnswerCheck.Diff answers = aa == null ? null : AnswerCheck.compare(ab, aa);
        List<?> bl = (List<?>) runBefore.get("levels");
        List<?> al = runAfter == null ? List.of() : (List<?>) runAfter.get("levels");
        @SuppressWarnings("unchecked")
        ProofVerdict.Result v = ProofVerdict.decide(new ProofVerdict.Input(what, page.toString(), target.p95Ms(),
                (List<Map<?, ?>>) (List<?>) bl, (List<Map<?, ?>>) (List<?>) al, tb, ta, limit, answers, afterProblem));
        if (ab != null) result.put("answersBefore", ab.toJson());
        if (aa != null) result.put("answersAfter", aa.toJson());
        if (answers != null) result.put("answersSame", answers.same());
        if (answers != null) result.put("answersDiff", answers.toJson());
        if (ab != null) result.put("baselineHash", ab.baselineHash());
        result.put("ran", true);
        result.put("beforeLevels", bl);
        result.put("afterLevels", al);
        result.put("beforeRunIds", runBefore.get("runIds"));
        result.put("afterRunIds", runAfter == null ? List.of() : runAfter.get("runIds"));
        result.putAll(v.toJson());
        try { // the evidence packet (contract v1) for CTX//COMPILE and the dashboard; a write failure never changes the verdict
            java.time.Instant now = clock.instant();
            Map<String, Object> packet = com.proofix.agent.evidence.EvidencePacket.fromProof(result, page.toString(), target.p95Ms(),
                    setup.chatId() + "-proof-" + now.getEpochSecond(), now);
            result.put("evidenceFile", com.proofix.agent.evidence.EvidencePacket.write(
                    com.proofix.agent.evidence.EvidencePacket.dir(setup.env(), setup.dataRoot()), packet).toString());
        } catch (java.io.IOException | RuntimeException e) {
            result.put("evidenceFile", "not written: " + e.getMessage());
        }
        result.put("note", "Relay DevBuddy's result line as it is: \"" + v.headline() + "\". Never say a fix works unless the "
                + "result is PROVEN; the proof is about " + what + ", not about any fix a report proposed.");
        result.put("budget", budgetJson());
        return result;
    }

    /** Null when the started copy runs its own classes, else why there is no verdict ({@link JavaCode}). A stand-in without a process is not asked. */
    private String foreignCode(Path copy, java.util.Set<Path> given, String side) {
        if (app.pid() < 0) return null;
        JavaCode.Seen seen = JavaCode.check(java.net.URI.create(setup.baseUrl()).getPort(), app.pid(), copy, given);
        if (seen.why() != null) out.println(PREFIX + side + (seen.from() == null ? " can't be compared." : " runs " + seen.from() + ".")); // folders are for the terminal only
        return seen.why();
    }

    private Path log(String what) {
        return setup.dataRoot().resolve("apps").resolve(setup.chatId() + "-" + what + ".log");
    }

    private Map<String, Object> budgetJson() {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("testsLeft", budget.testsLeft());
        b.put("secondsLeft", budget.timeLeft().toSeconds());
        return b;
    }
}
