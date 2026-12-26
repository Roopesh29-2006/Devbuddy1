package com.proofix.agent;

import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmCallsLimitExceededException;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import com.proofix.agent.approval.Approver;
import com.proofix.agent.budget.Budget;
import com.proofix.agent.chats.ChatStore;
import com.proofix.agent.chats.Redact;
import com.proofix.agent.evidence.Ledger;
import com.proofix.agent.evidence.NumberCheck;
import com.proofix.agent.evidence.ReplyGuard;
import com.proofix.agent.model.ModelErrors;
import com.proofix.agent.model.RetryingLlm;
import com.proofix.agent.report.ReportTool;
import com.proofix.agent.report.ReportValidator;
import com.proofix.agent.text.ForPeople;
import com.proofix.agent.verdict.SetTargetTool;
import com.proofix.agent.verdict.StepUps;
import com.proofix.agent.verdict.Target;
import com.proofix.agent.app.AppController;
import com.proofix.agent.experiment.ExperimentTool;
import com.proofix.agent.experiment.Experiments;
import com.proofix.agent.settings.Settings;
import com.proofix.agent.chats.ErrorLog;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.CrashReporter;
import com.proofix.agent.tools.ChatRuns;
import com.proofix.agent.tools.ReadTools;
import com.proofix.agent.tools.StepUpExecutor;
import com.proofix.agent.tools.StepUpTool;
import com.proofix.agent.tools.ToolObserver;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One chat: the ADK runner with the fixed tools, the per-chat budget, and the saved chat. Every
 * user message, agent reply, tool call and result, approval and report is saved as it happens.
 */
public final class ChatSession {

    /** Model calls per question at most (ADK's RunConfig limit). */
    public static final int MAX_MODEL_CALLS = Thresholds.MAX_MODEL_CALLS_PER_QUESTION;
    /** Model calls for the one correction of a reply whose numbers were not backed. */
    public static final int MAX_CORRECTION_CALLS = Thresholds.MAX_MODEL_CALLS_PER_CORRECTION;
    static final String APP = "devbuddy";
    static final String USER = "local";

    /** Starts a reply when a test was declined (or a report refused) and no report was shown in that question. */
    public static final String NO_FRESH_TEST = "No fresh test, so no verdict.";

    /** The tools whose results hold this chat's own runs. */
    static final java.util.Set<String> MAKES_RUNS = java.util.Set.of("run_stepup", "run_experiment", "prove_fix", "run_rate_test");

    /** FAILED: the question could not be answered; {@link #lastFailure()} says why. */
    public enum Outcome { ANSWERED, CALL_LIMIT, FAILED }

    public static String savedSuffix(String id) {
        return "; your chat is saved, resume with chat --resume " + id;
    }

    private final PrintStream out;
    /** The DevBuddy page, or null (the console). */
    private final com.proofix.agent.ui.UiEvents ui;
    /** prove_fix, also called directly from the page. */
    private final com.proofix.agent.proof.ProveTool proveTool;
    /** The page of this chat's latest step-up (from run_stepup results). */
    private volatile String lastStepUpPage;
    private final ChatStore.Chat chat;
    private final Budget budget;
    private final ReportTool reportTool;
    private final ReportValidator validator;
    /** In the current question: a report was shown; a test was declined or a report refused for want of one. */
    private boolean reportShown;
    private boolean noFreshTest;
    /** In the current question: the pages a fresh step-up or experiment ran on, and whether submit_report was called. */
    private final java.util.Set<String> testedPages = new java.util.LinkedHashSet<>();
    private boolean submitCalled;
    private final InMemoryRunner runner;
    private final Session session;
    private String context;
    private final String modelName;
    private final Redact redact;
    private final PrintStream debug;
    private ModelErrors.Failure lastFailure;
    private final Target target;
    private final StepUps stepUps = new StepUps();
    /** This chat's setting experiments. */
    private final Experiments experiments = new Experiments();
    /** This chat's fix proofs. */
    private final com.proofix.agent.proof.Proofs proofs = new com.proofix.agent.proof.Proofs();
    /** The runs this chat made (every other saved run is history). */
    private final ChatRuns chatRuns;
    /** The numbers this chat's tool results back (and what the person typed): the evidence guard's reference. */
    private final Ledger ledger = new Ledger();
    private boolean toldTarget;
    /** The agent's text of the current run, held back until it is checked. */
    private final List<String> pending = new ArrayList<>();

    /**
     * {@code model} is wrapped in {@link RetryingLlm} by the caller; {@code context} (or null) is
     * the earlier conversation of a resumed chat, sent once with the first question. {@code debug}
     * (or null) gets the redacted cause chain of a failure.
     */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context, String modelName, Redact redact,
                       PrintStream debug, Target target, java.time.ZoneId zone) {
        this(graph, baseUrl, body, model, approver, executor, budget, out, chat, context, modelName, redact, debug, target, zone,
                null, null);
    }

    /**
     * {@code app} and {@code pool}: the app DevBuddy started (--app-start) and how its pool size is set;
     * null when the person started the app (then experiments are unavailable, and the tool says why).
     */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context, String modelName, Redact redact,
                       PrintStream debug, Target target, java.time.ZoneId zone, AppController app, Settings.Pool pool) {
        this(graph, baseUrl, body, model, approver, executor, budget, out, chat, context, modelName, redact, debug, target, zone,
                app, pool, null, null);
    }

    /**
     * {@code errorLog} (or null): where unexpected tool failures are logged; {@code beforeCall} (or null):
     * run before every tool call (tests inject a crash with it).
     */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context, String modelName, Redact redact,
                       PrintStream debug, Target target, java.time.ZoneId zone, AppController app, Settings.Pool pool,
                       ErrorLog errorLog, java.util.function.Consumer<String> beforeCall) {
        this(graph, baseUrl, body, model, approver, executor, budget, out, chat, context, modelName, redact, debug, target, zone,
                app, pool, errorLog, beforeCall, null);
    }

    /** {@code proofSetup} (or null: no proofs, the tool says why): what {@code prove_fix} needs from outside the chat. */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context, String modelName, Redact redact,
                       PrintStream debug, Target target, java.time.ZoneId zone, AppController app, Settings.Pool pool,
                       ErrorLog errorLog, java.util.function.Consumer<String> beforeCall,
                       com.proofix.agent.proof.ProveTool.Setup proofSetup) {
        this(graph, baseUrl, body, model, approver, executor, budget, out, chat, context, modelName, redact, debug, target, zone,
                app, pool, errorLog, beforeCall, proofSetup, null);
    }

    /**
     * {@code ui} (or null: the console): the DevBuddy page. With it, replies, reports and DevBuddy's own results
     * go to the page as events instead of {@code out}.
     */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context, String modelName, Redact redact,
                       PrintStream debug, Target target, java.time.ZoneId zone, AppController app, Settings.Pool pool,
                       ErrorLog errorLog, java.util.function.Consumer<String> beforeCall,
                       com.proofix.agent.proof.ProveTool.Setup proofSetup, com.proofix.agent.ui.UiEvents ui) {
        this(graph, baseUrl, body, model, approver, executor, budget, out, chat, context, modelName, redact, debug, target, zone, app,
                pool, errorLog, beforeCall, proofSetup, ui, null);
    }

    /**
     * {@code rateTool} (or null): makes {@code run_rate_test} from the logged approver, when the chat was started with
     * {@code --config devbuddy.yml}.
     */
    public ChatSession(Path graph, String baseUrl, byte[] body, BaseLlm model, Approver approver, StepUpExecutor executor,
                       Budget budget, PrintStream out, ChatStore.Chat chat, String context, String modelName, Redact redact,
                       PrintStream debug, Target target, java.time.ZoneId zone, AppController app, Settings.Pool pool,
                       ErrorLog errorLog, java.util.function.Consumer<String> beforeCall,
                       com.proofix.agent.proof.ProveTool.Setup proofSetup, com.proofix.agent.ui.UiEvents ui,
                       java.util.function.Function<Approver, AgentTool> rateTool) {
        this.ui = ui;
        this.out = out;
        this.target = target;
        this.chatRuns = new ChatRuns(zone);
        boolean roundFinalAtResume = false;
        for (Map<String, Object> e : chat.entries()) { // a resumed chat: its earlier results and step-ups still count
            if ("report".equals(e.get("type"))) roundFinalAtResume = true;
            if ("check".equals(e.get("type")) && "crash".equals(e.get("kind")) && "submit_report".equals(e.get("tool"))) {
                roundFinalAtResume = true;
            }
            if ("tool_result".equals(e.get("type")) && e.get("result") instanceof Map<?, ?> r) {
                ledger.addToolResult(r);
                if ("run_stepup".equals(e.get("tool"))) {
                    stepUps.add(r);
                    if (Boolean.TRUE.equals(r.get("ran")) && r.get("page") instanceof String p) lastStepUpPage = p;
                }
                if (MAKES_RUNS.contains(String.valueOf(e.get("tool")))) chatRuns.add(r);
                if ("run_experiment".equals(e.get("tool"))) experiments.add(r);
                if ("prove_fix".equals(e.get("tool"))) proofs.add(r);
                if (MAKES_RUNS.contains(String.valueOf(e.get("tool"))) && Boolean.TRUE.equals(r.get("ran"))) roundFinalAtResume = false;
            }
            if ("user".equals(e.get("type")) && e.get("text") instanceof String t) ledger.addTyped(t);
        }
        this.modelName = modelName;
        this.redact = redact;
        this.debug = debug;
        this.chat = chat;
        this.budget = budget;
        this.context = context;
        Approver logged = p -> {
            boolean yes = approver.approve(p);
            save("approval", map("question", p.question().strip(), "answer", yes ? "y" : "n"));
            return yes;
        };
        List<AgentTool> tools = new ArrayList<>(ReadTools.all(graph, chatRuns));
        StepUpTool stepUp = new StepUpTool(graph, baseUrl, body, budget, logged, executor, out, target);
        stepUp.events(ui); // levels and progress to the page (nothing without one)
        tools.add(stepUp);
        tools.add(new ExperimentTool(graph, stepUps, budget, logged, stepUp, app, pool, experiments, target, out));
        this.proveTool = new com.proofix.agent.proof.ProveTool(stepUps, budget, logged, stepUp, app, pool, target, out, proofSetup);
        proveTool.events(ui);
        tools.add(proveTool);
        tools.add(new SetTargetTool(target, stepUps, p95 -> {
            try {
                chat.target(p95, "chat");
            } catch (ChatStore.StoreException x) {
                out.println("chat: warning: " + x.getMessage());
            }
            save("target", map("p95Ms", p95, "source", "chat"));
            emit("target", map("target", target.describe(), "targetP95Ms", p95));
            for (String page : stepUps.all().keySet()) emitVerdict(page); // the verdicts against the new target
        }));
        this.validator = new ReportValidator(graph, ledger, stepUps, target, chatRuns);
        validator.setExperiments(experiments); // their findings, the one allowed cross-session comparison, the setting rule
        validator.setProofs(proofs); // the Proof section, and before/after as an allowed comparison
        this.reportTool = new ReportTool(validator, ui == null ? out : new PrintStream(java.io.OutputStream.nullOutputStream()),
                new ReportTool.Sink() {
            @Override
            public void printed(com.proofix.agent.report.Report r, boolean verified, String text) {
                printed(r, verified, text, null);
            }

            @Override
            public void printed(com.proofix.agent.report.Report r, boolean verified, String text,
                                com.proofix.agent.report.ReportRenderer.Structured structured) {
                reportShown = true;
                save("report", map("verified", verified, "report", r.toJson(), "rendered", text));
                Map<String, Object> e = map("page", r.page(), "verified", verified, "rendered", text);
                if (structured != null) e.putAll(structured.toJson());
                emit("report", e);
            }

            @Override
            public void checked(int attempt, List<String> failed, String action) {
                save("check", map("kind", "report", "attempt", attempt, "failed", failed, "action", action));
            }
        });
        tools.add(reportTool);
        if (rateTool != null) tools.add(rateTool.apply(logged));
        if (roundFinalAtResume) reportTool.markFinal(); // a resumed chat whose last round already has its report
        ToolObserver observer = new ToolObserver() {
            @Override
            public void called(String tool, Map<String, Object> args) {
                save("tool_call", map("tool", tool, "args", args));
                if (tool.equals("submit_report")) submitCalled = true;
                if (MAKES_RUNS.contains(tool) && out instanceof com.proofix.agent.ui.UiLines lines) lines.openRun(runLabel(tool, args));
            }

            @Override
            public void returned(String tool, Map<String, Object> result) {
                save("tool_result", map("tool", tool, "result", result));
                if (MAKES_RUNS.contains(tool) && out instanceof com.proofix.agent.ui.UiLines lines) lines.endRun();
                if (MAKES_RUNS.contains(tool)) chatRuns.add(result); // its runs are this chat's
                if (tool.equals("run_stepup")) noFreshTest = !Boolean.TRUE.equals(result.get("ran"));
                if (tool.equals("submit_report") && ReportValidator.FRESH_FIRST.equals(result.get("error"))) noFreshTest = true;
                ledger.addToolResult(result);
                if (MAKES_RUNS.contains(tool) && Boolean.TRUE.equals(result.get("ran"))) {
                    reportTool.newRound();
                    if (result.get("page") instanceof String p) testedPages.add(p);
                }
                if (debug != null && tool.equals("submit_report") && result.get("notes") instanceof List<?> notes) {
                    for (Object n : notes) debug.println("report note: " + n); // what the checker changed, --debug only
                }
                if (tool.equals("run_stepup")) {
                    stepUps.add(result);
                    saveBudget();
                    if (Boolean.TRUE.equals(result.get("ran")) && result.get("page") instanceof String p) {
                        lastStepUpPage = p;
                        emitVerdict(p);
                    }
                }
                if (tool.equals("run_experiment")) {
                    experiments.add(result);
                    saveBudget();
                    if (Boolean.TRUE.equals(result.get("ran"))) emit("experiment", experimentCard(result));
                }
                if (tool.equals("prove_fix")) {
                    proofs.add(result);
                    saveBudget();
                    emit("proof", proofCard(result));
                }
            }
        };
        CrashReporter crashes = (tool, e) -> {
            if (MAKES_RUNS.contains(tool) && out instanceof com.proofix.agent.ui.UiLines lines) lines.endRun();
            boolean saved = errorLog != null && errorLog.write(tool, e);
            String line = "DevBuddy hit a bug while " + CrashReporter.doing(tool) + "."
                    + (saved ? " Details saved to " + errorLog.relative() : " The details could not be saved.");
            out.println(line);
            if (debug != null) debug.print(ModelErrors.trace(e, redact));
            save("check", map("kind", "crash", "tool", tool, "log", saved ? errorLog.relative() : null, "action", "shown: " + line));
            if (tool.equals("submit_report")) reportTool.markFinal(); // no more tries in this round
        };
        for (AgentTool t : tools) {
            t.observer(observer);
            t.crashes(crashes);
            t.beforeCall(beforeCall);
        }
        LlmAgent agent = DevBuddyAgent.build(model, tools);
        this.runner = new InMemoryRunner(agent, APP);
        this.session = runner.sessionService().createSession(APP, USER).blockingGet();
    }

    /** The full list of tool names (fixed). */
    public static List<String> toolNames() {
        return List.of("list_pages", "describe_page", "list_runs", "run_hotspots", "run_stepup", "run_experiment", "prove_fix",
                "set_target", "submit_report");
    }

    /** One question: runs the agent until it answers, prints its replies, saves everything. */
    public Outcome ask(String question) {
        save("user", map("text", question));
        emit("user", map("text", question));
        ledger.addTyped(question);
        reportShown = false;
        noFreshTest = false;
        testedPages.clear();
        submitCalled = false;
        String message = question;
        String targetLine = null;
        if (!toldTarget) { // once per session; set_target results tell the model about later changes
            targetLine = "(DevBuddy's response-time target for this chat: " + target.describe() + ".)";
            toldTarget = true;
        }
        if (context != null) {
            message = context + (targetLine == null ? "" : "\n" + targetLine) + "\n\nThe person's new question: " + question;
            context = null;
        } else if (targetLine != null) {
            message = targetLine + "\n" + question;
        }
        RunConfig config = RunConfig.builder().setMaxLlmCalls(MAX_MODEL_CALLS).build();
        try {
            runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText(message)), config)
                    .blockingForEach(this::onEvent);
            if (!testedPages.isEmpty() && !submitCalled) { // one nudge, not a retry: the report keeps its two tries
                save("check", map("kind", "nudge", "text", NUDGE));
                runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText(NUDGE)),
                        RunConfig.builder().setMaxLlmCalls(Thresholds.MAX_MODEL_CALLS_PER_NUDGE).build()).blockingForEach(this::onEvent);
            }
            boolean unchecked = fallbackIfNeeded();
            String reply = takePending();
            if (reply != null) show(reply, true, unchecked);
            return Outcome.ANSWERED;
        } catch (RuntimeException e) {
            boolean unchecked = fallbackIfNeeded();
            String partial = takePending();
            if (partial != null) show(partial, false, unchecked); // what the model said before it failed, checked, no retry
            if (find(e, LlmCallsLimitExceededException.class) != null) {
                String line = "DevBuddy stopped: this question used its " + MAX_MODEL_CALLS + " model calls. Ask again, or ask something narrower.";
                save("notice", map("text", line));
                if (ui == null) out.println(line);
                emit("notice", map("text", line));
                return Outcome.CALL_LIMIT;
            }
            lastFailure = ModelErrors.classify(e, modelName, redact);
            String line = lastFailure.line() + savedSuffix(chat.id());
            save("notice", map("text", line));
            if (ui == null) out.println(line);
            emit("error", map("text", line));
            if (debug != null) debug.print(ModelErrors.trace(e, redact));
            return Outcome.FAILED;
        }
    }

    /** Why the last question failed (null when none did). */
    public ModelErrors.Failure lastFailure() {
        return lastFailure;
    }

    /** The prompt of {@code chat --check}: one call, no tool needed. */
    static final String CHECK_PROMPT = "This is a connection check. Reply with the single word ok and do not call any tool.";

    /**
     * {@code chat --check}: one minimal real model call through the same agent, instruction and eight
     * tool declarations as a chat (no graph, no app, nothing saved). Null when it worked.
     */
    public static ModelErrors.Failure check(BaseLlm model, String modelName, Redact redact, PrintStream debug) {
        PrintStream nowhere = new PrintStream(java.io.OutputStream.nullOutputStream());
        Path noGraph = Path.of("devbuddy-check-no-graph.rl");
        Budget budget = new Budget(java.time.Clock.systemUTC());
        List<AgentTool> tools = new ArrayList<>(ReadTools.all(noGraph));
        tools.add(new StepUpTool(noGraph, "http://127.0.0.1:1", null, budget, p -> false, (p, l) -> {
            throw new IllegalStateException("no test runs during a check");
        }, nowhere));
        tools.add(new ExperimentTool(noGraph, new StepUps(), budget, p -> false, null, null, null, new Experiments(), new Target(),
                nowhere));
        tools.add(new com.proofix.agent.proof.ProveTool(new StepUps(), budget, p -> false, null, null, null, new Target(), nowhere,
                null));
        tools.add(new SetTargetTool(new Target(), new StepUps(), p -> { }));
        tools.add(new ReportTool(new ReportValidator(noGraph), nowhere, (r, v, t) -> { }));
        List<String> bad = new ArrayList<>();
        for (AgentTool t : tools) bad.addAll(com.proofix.agent.tools.DeclarationRules.check(t.declaration().orElseThrow()));
        if (!bad.isEmpty()) {
            return new ModelErrors.Failure(ModelErrors.Kind.OTHER, 0, "DevBuddy's tool declarations break Gemini's rules: "
                    + String.join("; ", bad));
        }
        InMemoryRunner runner = new InMemoryRunner(DevBuddyAgent.build(model, tools), APP);
        Session session = runner.sessionService().createSession(APP, USER).blockingGet();
        try {
            runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText(CHECK_PROMPT)),
                    RunConfig.builder().setMaxLlmCalls(3).build()).blockingForEach(e -> { });
            return null;
        } catch (RuntimeException e) {
            if (find(e, LlmCallsLimitExceededException.class) != null) return null; // it answered, with tools: still OK
            if (debug != null) debug.print(ModelErrors.trace(e, redact));
            return ModelErrors.classify(e, modelName, redact);
        }
    }

    private void onEvent(Event e) {
        if (!DevBuddyAgent.NAME.equals(e.author()) || !e.functionCalls().isEmpty()) return;
        StringBuilder text = new StringBuilder();
        e.content().flatMap(Content::parts).ifPresent(parts -> {
            for (Part p : parts) {
                if (p.thought().orElse(false)) continue;
                p.text().ifPresent(text::append);
            }
        });
        String t = text.toString().strip();
        if (!t.isEmpty()) pending.add(t);
    }

    private String takePending() {
        if (pending.isEmpty()) return null;
        String all = String.join("\n\n", pending);
        pending.clear();
        return all;
    }

    /**
     * The evidence guard for a free-text reply: numbers not backed by this chat's tool results get
     * one correction request (when {@code mayRetry}); still unbacked, the reply is shown with a warning
     * line. A suggested change without the untested or general-advice label gets a note. Every check
     * is saved.
     */
    /** The one extra message after a turn with fresh tests and no submit_report (never shown to the person). */
    public static final String NUDGE = "You ran tests in this turn but did not call submit_report. Call it now.";
    /** The line before the model's reply when no checked report was shown. */
    public static final String NOT_CHECKED = "Not checked as a report:";

    /**
     * When this turn ran fresh tests and no checked report was shown: prints DevBuddy's own results (the
     * code's verdict and Experiment section) and saves that it did. True when it did.
     */
    private boolean fallbackIfNeeded() {
        if (testedPages.isEmpty() || reportShown) return false;
        List<String> verdicts = new ArrayList<>();
        List<String> experimentLines = new ArrayList<>();
        List<String> proofLines = new ArrayList<>();
        for (String page : testedPages) {
            verdicts.add(validator.verdictLine(page));
            experimentLines.addAll(validator.experimentLines(page));
            proofLines.addAll(validator.proofLines(page));
        }
        String text = com.proofix.agent.report.ReportRenderer.fallback(verdicts, experimentLines, proofLines)
                + com.proofix.agent.app.FullSpeed.line() + "\n";
        if (ui == null) {
            out.println();
            out.print(text);
            out.flush();
        }
        save("fallback", map("pages", new ArrayList<>(testedPages), "rendered", text));
        Map<String, Object> e = map("page", testedPages.iterator().next(), "fallback", true, "rendered", text);
        e.putAll(com.proofix.agent.report.ReportRenderer.fallbackStructure(testedPages.iterator().next(), verdicts, experimentLines,
                proofLines).with(com.proofix.agent.app.FullSpeed.line()).toJson());
        emit("report", e);
        return true;
    }

    private void show(String reply, boolean mayRetry) {
        show(reply, mayRetry, false);
    }

    /** {@code unchecked}: no checked report was shown this turn, so the reply is labelled {@value #NOT_CHECKED}. */
    private void show(String reply, boolean mayRetry, boolean unchecked) {
        int attempt = 1;
        List<String> bad = ReplyGuard.unbacked(reply, ledger, target.p95Ms());
        if (!bad.isEmpty() && mayRetry) {
            save("check", map("kind", "reply", "attempt", 1, "text", reply, "checked", NumberCheck.written(reply), "failed", bad,
                    "action", "asked to correct"));
            runner.runAsync(USER, session.id(), Content.fromParts(Part.fromText(ReplyGuard.correction(bad))),
                    RunConfig.builder().setMaxLlmCalls(MAX_CORRECTION_CALLS).build()).blockingForEach(this::onEvent);
            String again = takePending();
            if (again != null) reply = again;
            bad = ReplyGuard.unbacked(reply, ledger, target.p95Ms());
            attempt = 2;
        }
        StringBuilder shown = new StringBuilder(ForPeople.round(reply)); // checked above as written, shown rounded
        if (noFreshTest && !reportShown && testedPages.isEmpty() && !reply.toLowerCase(java.util.Locale.ROOT).contains(NO_FRESH_TEST.toLowerCase(java.util.Locale.ROOT))) {
            shown.insert(0, NO_FRESH_TEST + " "); // no test ran: never a verdict
        }
        if (!bad.isEmpty()) shown.append('\n').append(ReplyGuard.WARNING_PREFIX).append(String.join(", ", bad));
        boolean note = ReplyGuard.untestedSuggestion(reply);
        if (note) shown.append('\n').append(ReplyGuard.UNTESTED_NOTE);
        save("check", map("kind", "reply", "attempt", attempt, "text", reply, "checked", NumberCheck.written(reply), "failed", bad,
                "action", bad.isEmpty() ? "shown" : "shown with a warning", "untestedNote", note));
        if (ui == null) {
            out.println();
            if (unchecked) out.println(NOT_CHECKED);
            out.println("DevBuddy> " + ForPeople.plain(shown.toString())); // no Markdown marks on the console
        }
        emit("agent", map("text", ForPeople.plain(shown.toString()), "notChecked", unchecked, "warned", !bad.isEmpty()));
        save("agent", map("text", shown.toString())); // the text as the model wrote it (rounded)
    }

    private static <T extends Throwable> T find(Throwable t, Class<T> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) return type.cast(c);
            if (c.getCause() == c) break;
        }
        return null;
    }

    /** What the page's Experiment card shows: DevBuddy's own lines and the two runs' slowest 5% at the compared level. */
    private Map<String, Object> experimentCard(Map<String, Object> r) {
        Map<String, Object> c = map("page", r.get("page"), "setting", r.get("setting"), "value", r.get("value"), "current",
                r.get("current"), "classification", r.get("classification"), "summary", r.get("summary"),
                "comparedAtUsers", r.get("comparedAtUsers"), "targetP95Ms", target.p95Ms());
        if (r.get("perLevel") instanceof List<?> per) {
            for (Object o : per) {
                if (o instanceof Map<?, ?> l && l.get("users") != null && l.get("users").equals(r.get("comparedAtUsers"))) {
                    if (l.get("baseline") instanceof Map<?, ?> b) c.put("beforeP95Ms", b.get("p95Ms"));
                    if (l.get("experiment") instanceof Map<?, ?> x) c.put("withP95Ms", x.get("p95Ms"));
                }
            }
        }
        return c;
    }

    /** What the page's Proof card shows: DevBuddy's result, its lines and (when the speed was compared) the two p95s. */
    private Map<String, Object> proofCard(Map<String, Object> r) {
        Map<String, Object> c = map("page", r.get("page"), "what", r.get("what") != null ? r.get("what") : r.get("ref"),
                "before", r.get("before"), "after", r.get("after"), "targetP95Ms", target.p95Ms());
        if (r.get("summary") instanceof String headline && r.get("lines") instanceof List<?> lines) {
            c.put("result", r.get("result"));
            c.put("headline", headline);
            c.put("lines", lines);
            c.put("comparedAtUsers", r.get("comparedAtUsers"));
            c.put("beforeP95Ms", r.get("beforeP95Ms"));
            c.put("afterP95Ms", r.get("afterP95Ms"));
            if (r.get("broke") != null) c.put("broke", r.get("broke"));
            if (r.get("testsAfter") != null) c.put("testsAfter", r.get("testsAfter"));
        } else {
            c.put("result", "NOT RUN");
            c.put("why", r.get("refused") != null ? r.get("refused") : r.get("why") != null ? r.get("why")
                    : r.get("approved") != null ? "you said no to the proof" : r.get("error"));
        }
        return c;
    }

    /** What the page calls a run's progress group: "Load test of GET /a", "Experiment on GET /a", "Proof of fix/x on GET /a". */
    static String runLabel(String tool, Map<String, Object> args) {
        String page = args != null && args.get("page") instanceof String p && !p.isBlank() ? " on " + p.strip() : "";
        return switch (tool) {
            case "run_stepup" -> "Load test" + (page.isEmpty() ? "" : " of" + page.substring(3));
            case "run_experiment" -> "Experiment" + page;
            case "run_rate_test" -> "Rate test";
            default -> "Proof" + (args != null && args.get("ref") instanceof String r && !r.isBlank() ? " of " + r.strip() : "") + page;
        };
    }

    /** The page this chat last ran a step-up on (the default page of a proof asked from the page), or null. */
    public String lastStepUpPage() {
        return lastStepUpPage;
    }

    /**
     * A proof asked from the page ("Test a fix"): {@code prove_fix} called directly in code, through the same
     * approval, saved and logged like a model's call; the model is not asked. {@code page} null: the page of the
     * latest step-up in this chat.
     */
    public void proveFromPage(String ref, String page) {
        String p = page != null && !page.isBlank() ? page.strip() : lastStepUpPage;
        if (p == null) {
            emit("error", map("text", "Run a step-up of a page first (ask about it), or choose the page, then test a fix."));
            return;
        }
        String text = "Test my fix on " + ref + " for " + p + " (from the page)";
        save("user", map("text", text));
        ledger.addTyped(text);
        emit("user", map("text", text));
        Map<String, Object> r = proveTool.invoke(map("page", p, "ref", ref));
        String line = r.get("summary") instanceof String s ? s
                : r.get("refused") != null ? "Not proven: " + r.get("refused")
                : r.get("why") != null ? "Not proven: " + r.get("why")
                : r.get("approved") != null ? "Not proven: you said no to the proof."
                : "Not proven: " + r.get("error");
        save("notice", map("text", line));
        emit("notice", map("text", line));
    }

    /** The code's verdict line for {@code page} (this chat's latest step-up of it), to the page's verdict strip. */
    private void emitVerdict(String page) {
        if (ui == null) return;
        emit("verdict", map("page", page, "line", validator.verdictLine(page), "missed", validator.targetMissed(page)));
    }

    /** Sends an event to the page (nothing without one). */
    private void emit(String type, Map<String, Object> fields) {
        if (ui != null) ui.emit(type, fields);
    }

    private void saveBudget() {
        emit("budget", map("testsLeft", budget.testsLeft(), "tests", Budget.MAX_TESTS, "secondsLeft", budget.timeLeft().toSeconds()));
        try {
            chat.budget(budget.testsUsed(), budget.timeUsed());
        } catch (ChatStore.StoreException e) {
            out.println("chat: warning: " + e.getMessage());
        }
    }

    private void save(String type, Map<String, Object> fields) {
        try {
            chat.add(type, fields);
        } catch (ChatStore.StoreException e) {
            out.println("chat: warning: " + e.getMessage());
        }
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /**
     * The earlier conversation of a saved chat, for a resumed session: what was asked, answered,
     * measured and reported (tool results of tests and reports in full, read tools by name only).
     */
    public static String context(ChatStore.Chat chat) {
        StringBuilder s = new StringBuilder("(Earlier in this chat, for context. Tests already run in this chat: ")
                .append(chat.testsUsed()).append(" of ").append(Budget.MAX_TESTS).append(".)\n");
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        for (Map<String, Object> e : chat.entries()) {
            String line;
            try {
                line = switch (String.valueOf(e.get("type"))) {
                    case "user" -> "The person: " + e.get("text");
                    case "agent" -> "You: " + e.get("text");
                    case "approval" -> "Asked: " + e.get("question") + " Answer: " + e.get("answer");
                    case "tool_result" -> "run_stepup".equals(e.get("tool")) ? "run_stepup result: " + om.writeValueAsString(e.get("result"))
                            : "prove_fix".equals(e.get("tool")) && e.get("result") instanceof Map<?, ?> r && r.get("summary") != null
                            ? "prove_fix result: " + r.get("summary") : null;
                    case "report" -> "Report shown (verified " + e.get("verified") + "): " + om.writeValueAsString(e.get("report"));
                    default -> null;
                };
            } catch (com.fasterxml.jackson.core.JsonProcessingException x) {
                line = null;
            }
            if (line != null) s.append(line).append('\n');
        }
        String all = s.toString();
        int max = Thresholds.MAX_RESUME_CONTEXT_CHARS;
        return all.length() <= max ? all.strip() : "(Earlier in this chat, shortened.)\n" + all.substring(all.length() - max).strip();
    }

    /** Reprints a saved chat for the person (what they said, the replies, approvals and reports). */
    public static void reprint(ChatStore.Chat chat, PrintStream out) {
        for (Map<String, Object> e : chat.entries()) {
            switch (String.valueOf(e.get("type"))) {
                case "user" -> out.println("you> " + e.get("text"));
                case "agent" -> out.println("DevBuddy> " + ForPeople.plain(String.valueOf(e.get("text"))));
                case "approval" -> out.println(e.get("question") + " " + e.get("answer"));
                case "notice" -> out.println(e.get("text"));
                case "fallback" -> {
                    if (e.get("rendered") instanceof String text) out.print(text);
                }
                case "report" -> {
                    if (e.get("rendered") instanceof String text) {
                        out.print(text); // exactly what was shown then
                    } else if (e.get("report") instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> args = (Map<String, Object>) m;
                        com.proofix.agent.report.Report r = com.proofix.agent.report.Report.parse(args, new ArrayList<>());
                        out.print(com.proofix.agent.report.ReportRenderer.render(r, Boolean.TRUE.equals(e.get("verified"))
                                ? List.of() : List.of("this report was shown unverified when it was made")));
                    }
                }
                default -> { }
            }
        }
    }
}
