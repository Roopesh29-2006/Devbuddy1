package com.proofix.agent.report;

import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.ToolException;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code submit_report}: the model hands in the final report as structured data; our code checks
 * it ({@link ReportValidator}) and renders it ({@link ReportRenderer}). A report with problems or
 * failing claims (an unknown reference, a value or a written number the measurements do not back)
 * is sent back once with the list. The second try is printed either way: every claim that still
 * fails is removed and shown as "Removed: a claim not backed by measurements."; shape problems
 * that cannot be removed cleanly leave a visible UNVERIFIED warning. Every check is logged. Once a
 * round's report is shown (or the tool crashed), further calls get {@link #ALREADY_FINAL} without a
 * check, until a fresh test opens a new round ({@link #newRound()}). A report
 * before any step-up of its page in this chat is refused ({@link ReportValidator#FRESH_FIRST}).
 */
public final class ReportTool extends AgentTool {

    /** Gets every printed report (the saved chat). */
    public interface Sink {
        void printed(Report report, boolean verified, String rendered);

        /** The same, with the structured report the text was printed from (the page shows it). */
        default void printed(Report report, boolean verified, String rendered, ReportRenderer.Structured structured) {
            printed(report, verified, rendered);
        }

        /** One check: the try (1 or 2), what failed, and what our code did (sent back, removed, shown). */
        default void checked(int attempt, List<String> failed, String action) { }
    }

    private final ReportValidator validator;
    private final PrintStream out;
    private final Sink sink;
    private int failedTries;
    private boolean finalRound;
    private int checksRun;

    public ReportTool(ReportValidator validator, PrintStream out, Sink sink) {
        super("submit_report", "Hands in the final report as structured data; DevBuddy checks it and shows it. Use shape "
                + "\"problem\" (problem, rootCause with status measured or hypothesis, evidence, proposedFix) or "
                + "\"healthy\" (verdict, whyItHoldsUp, evidence, limits, watchOuts). Every claim needs evidence: a runId with a "
                + "metric name from the tool results (and the node id when the metric belongs to a step, database or pool), "
                + "or a node id from the map. Every number in a claim must match the measurements. Put what is still not "
                + "known in stillUnknown. If the answer is sent back, fix what it lists and hand it in again.");
        this.validator = validator;
        this.out = out;
        this.sink = sink;
    }

    static Schema ref() {
        Map<String, Schema> p = new LinkedHashMap<>();
        p.put("runId", Schema.builder().type(Type.Known.STRING).description("A run id from list_runs or run_stepup.").build());
        p.put("metric", Schema.builder().type(Type.Known.STRING).description("A metric name exactly as in the tool results, "
                + "for example p95Ms, avgMs, errors, rateLimited, selfShare, selfMsPerRequest, callsPerRequest.").build());
        p.put("node", Schema.builder().type(Type.Known.STRING).description("A node id from the tool results (the id field).").build());
        p.put("value", Schema.builder().type(Type.Known.NUMBER).description("The number this claim relies on.").build());
        return Schema.builder().type(Type.Known.OBJECT).properties(p).build();
    }

    static Schema claim(boolean withStatus) {
        Map<String, Schema> p = new LinkedHashMap<>();
        p.put("text", Schema.builder().type(Type.Known.STRING).description("One plain sentence, with its numbers.").build());
        p.put("evidence", Schema.builder().type(Type.Known.ARRAY).items(ref()).description("At least one reference.").build());
        if (withStatus) {
            p.put("status", Schema.builder().type(Type.Known.STRING).enum_("measured", "hypothesis")
                    .description("measured when the numbers show it, else hypothesis.").build());
        }
        Schema.Builder b = Schema.builder().type(Type.Known.OBJECT).properties(p);
        return (withStatus ? b.required("text", "evidence", "status") : b.required("text", "evidence")).build();
    }

    static Schema claims() {
        return Schema.builder().type(Type.Known.ARRAY).items(claim(false)).build();
    }

    static Schema texts() {
        return Schema.builder().type(Type.Known.ARRAY).items(Schema.builder().type(Type.Known.STRING)).build();
    }

    @Override
    public List<Param> params() {
        return List.of(
                Param.schema("shape", Schema.builder().type(Type.Known.STRING).enum_(Report.PROBLEM, Report.HEALTHY).build(),
                        "problem when a problem was found, healthy when the page held up within what was tested.", true),
                Param.of("page", Type.Known.STRING, "The page the report is about, for example \"POST /accounts\".", true),
                Param.schema("problem", claim(false), "Shape problem: what goes wrong, with numbers.", false),
                Param.schema("rootCause", claim(true), "Shape problem: why, and whether it is measured or a hypothesis.", false),
                Param.schema("evidence", claims(), "Both shapes: the measurements behind the conclusion.", true),
                Param.schema("proposedFix", claim(false), "Shape problem: the change to make, naming the step.", false),
                Param.schema("proof", claims(), "Leave empty: DevBuddy fills this in (no before/after run exists yet).", false),
                Param.schema("verdict", claim(false), "Shape healthy: for example \"No problem found up to 100 users\". "
                        + "Never claim perfection.", false),
                Param.schema("whyItHoldsUp", claims(), "Shape healthy: each reason with its measured numbers.", false),
                Param.schema("limits", texts(), "What was not tested: higher load, other pages, real network, ...", false),
                Param.schema("watchOuts", claims(), "Shape healthy: the part closest to its limit.", false),
                Param.schema("stillUnknown", texts(), "What the tests could not show.", false));
    }

    /**
     * A new report round: a fresh step-up or experiment ran ({@code ran: true}, any turn, also the same
     * turn). It opens at chat start too. A round has two tries; it ends when a report is shown or the
     * tool crashed ({@link #markFinal()}). The "fresh step-up first" refusal is no try and ends nothing.
     */
    public synchronized void newRound() {
        failedTries = 0;
        finalRound = false;
    }

    /** The old name of {@link #newRound()}. */
    public synchronized void reset() {
        newRound();
    }

    /** Ends the round: later calls get {@link #ALREADY_FINAL} until a fresh test opens a new round. */
    public synchronized void markFinal() {
        finalRound = true;
    }

    public synchronized boolean isFinal() {
        return finalRound;
    }

    /** How often the validator ran (tests: "already final" never runs it). */
    synchronized int checksRun() {
        return checksRun;
    }

    /** The answer once the round's report is final. */
    public static final String ALREADY_FINAL = "The report is already final. Do not call submit_report again; answer the person briefly.";

    @Override
    protected synchronized Map<String, Object> call(Map<String, Object> args) throws ToolException {
        if (finalRound) {
            sink.checked(0, List.of(), "refused: the report is already final");
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("accepted", false);
            done.put("note", ALREADY_FINAL);
            return done; // the validator does not run
        }
        if (validator.needsFreshStepUp(args.get("page") instanceof String p ? p : null)) {
            sink.checked(failedTries + 1, List.of(ReportValidator.FRESH_FIRST), "refused: no fresh step-up");
            Map<String, Object> refused = new LinkedHashMap<>();
            refused.put("accepted", false);
            refused.put("error", ReportValidator.FRESH_FIRST);
            return refused; // not a failed try: nothing was checked
        }
        checksRun++;
        ReportValidator.Result r = validator.check(args);
        Map<String, Object> answer = new LinkedHashMap<>();
        if (!r.ok() && failedTries == 0) {
            failedTries++;
            sink.checked(1, r.messages(), "sent back");
            answer.put("accepted", false);
            answer.put("problems", r.messages());
            if (!r.notes().isEmpty()) answer.put("notes", r.notes());
            answer.put("note", "Fix these and call submit_report again. Cite only runs, metrics and node ids that the tools "
                    + "returned, and write only numbers that match them. This is the last try: claims that still fail "
                    + "will be removed.");
            return answer;
        }
        Report shown = r.report();
        java.util.Set<String> failing = new java.util.LinkedHashSet<>(r.failingClaims());
        String fixNote = null;
        boolean onlySettingIssues = r.fixCut() != null && r.issues().stream().filter(i -> i.where().equals("proposedFix"))
                .allMatch(i -> i.reason().startsWith(ReportValidator.SETTING_RULED_OUT));
        if (onlySettingIssues) { // the rest of the fix stays: only the sentences about the ruled-out setting go
            fixNote = String.join(" ", r.fixCut().lines());
            if (!r.fixCut().kept().isBlank()) {
                failing.remove("proposedFix");
                shown = shown.withProposedFix(new Report.Claim(r.fixCut().kept(), shown.proposedFix().evidence(), Report.Claim.UNTESTED));
            }
        }
        if (!failing.isEmpty()) shown = shown.withRemoved(failing);
        boolean verified = r.problems().isEmpty();
        ReportRenderer.Structured structured = ReportRenderer.structure(shown, new ReportRenderer.Context(validator.verdictLine(shown.page()),
                validator.targetMissed(shown.page()), r.problems(), r.downgraded(), validator.experimentLines(shown.page()), fixNote,
                validator.proofLines(shown.page()))).with(com.proofix.agent.app.FullSpeed.line());
        String text = ReportRenderer.render(structured);
        out.println();
        out.print(text);
        out.flush();
        sink.checked(failedTries + 1, r.messages(), r.issues().isEmpty() ? "shown" : "shown, failing claims removed");
        sink.printed(shown, verified, text, structured);
        failedTries = 0;
        finalRound = true; // this round's report is shown: no more tries until a fresh test
        answer.put("accepted", true);
        answer.put("verified", verified);
        if (!r.issues().isEmpty()) {
            List<String> removed = new ArrayList<>();
            for (ReportValidator.Issue i : r.issues()) removed.add(i.message());
            answer.put("removedClaims", removed);
        }
        if (!r.notes().isEmpty()) answer.put("notes", r.notes());
        answer.put("note", "The report is shown to the person. Do not repeat it; answer follow-up questions briefly.");
        return answer;
    }
}
