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
 * unknown references is sent back once with the list; the second try is printed either way, with
 * a visible UNVERIFIED warning when references are still unknown. A report that still does not
 * have its shape is printed as far as it goes, also marked unverified.
 */
public final class ReportTool extends AgentTool {

    /** Gets every printed report (the saved chat). */
    public interface Sink {
        void printed(Report report, boolean verified, String rendered);
    }

    private final ReportValidator validator;
    private final PrintStream out;
    private final Sink sink;
    private int failedTries;

    public ReportTool(ReportValidator validator, PrintStream out, Sink sink) {
        super("submit_report", "Hands in the final report as structured data; DevBuddy checks it and shows it. Use shape "
                + "\"problem\" (problem, rootCause with status measured or hypothesis, evidence, proposedFix, proof) or "
                + "\"healthy\" (verdict, whyItHoldsUp, evidence, limits, watchOuts). Every claim needs evidence: a runId with a "
                + "metric name from the tool results (and the node id when the metric belongs to a step, database or pool), "
                + "or a node id from the map. Put what is still not known in stillUnknown. If the answer is sent back, fix "
                + "what it lists and hand it in again.");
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
        return Schema.builder().type(Type.Known.OBJECT).properties(p).required("text", "evidence").build();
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
                Param.of("page", Type.Known.STRING, "The page the report is about, for example \"POST /checkout\".", true),
                Param.schema("problem", claim(false), "Shape problem: what goes wrong, with numbers.", false),
                Param.schema("rootCause", claim(true), "Shape problem: why, and whether it is measured or a hypothesis.", false),
                Param.schema("evidence", claims(), "Both shapes: the measurements behind the conclusion.", true),
                Param.schema("proposedFix", claim(false), "Shape problem: the change to make, naming the step.", false),
                Param.schema("proof", claims(), "Shape problem: the numbers that show the cause.", false),
                Param.schema("verdict", claim(false), "Shape healthy: for example \"No problem found up to 100 users\". "
                        + "Never claim perfection.", false),
                Param.schema("whyItHoldsUp", claims(), "Shape healthy: each reason with its measured numbers.", false),
                Param.schema("limits", texts(), "What was not tested: higher load, other pages, real network, ...", false),
                Param.schema("watchOuts", claims(), "Shape healthy: the part closest to its limit.", false),
                Param.schema("stillUnknown", texts(), "What the tests could not show.", false));
    }

    /** A new question may bring a new report with its own retry. */
    public synchronized void reset() {
        failedTries = 0;
    }

    @Override
    protected synchronized Map<String, Object> call(Map<String, Object> args) throws ToolException {
        ReportValidator.Result r = validator.check(args);
        Map<String, Object> answer = new LinkedHashMap<>();
        if (!r.ok() && failedTries == 0) {
            failedTries++;
            List<String> all = new ArrayList<>(r.problems());
            all.addAll(r.unknownRefs());
            answer.put("accepted", false);
            answer.put("problems", all);
            answer.put("note", "Fix these and call submit_report again. Cite only runs, metrics and node ids that the tools "
                    + "returned. This is the last try before the report is shown as unverified.");
            return answer;
        }
        List<String> unverified = new ArrayList<>(r.unknownRefs());
        unverified.addAll(r.problems());
        boolean verified = unverified.isEmpty();
        String text = ReportRenderer.render(r.report(), unverified);
        out.println();
        out.print(text);
        out.flush();
        sink.printed(r.report(), verified, text);
        failedTries = 0;
        answer.put("accepted", true);
        answer.put("verified", verified);
        if (!r.notes().isEmpty()) answer.put("notes", r.notes());
        answer.put("note", "The report is shown to the person. Do not repeat it; answer follow-up questions briefly.");
        return answer;
    }
}
