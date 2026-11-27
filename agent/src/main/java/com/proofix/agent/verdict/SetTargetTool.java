package com.proofix.agent.verdict;

import com.google.genai.types.Type;
import com.proofix.agent.tools.AgentTool;
import com.proofix.agent.tools.ToolException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code set_target(p95Ms)}: records the response-time target the person stated in the chat
 * ({@value Target#MIN_P95_MS}-{@value Target#MAX_P95_MS} ms). From then on our code judges every level
 * against it. The new value is saved with the chat.
 */
public final class SetTargetTool extends AgentTool {

    /** Gets every change (the saved chat). */
    public interface Sink {
        void changed(int p95Ms);
    }

    private final Target target;
    private final StepUps stepUps;
    private final Sink sink;

    public SetTargetTool(Target target, StepUps stepUps, Sink sink) {
        super("set_target", "Records the person's response-time target: the slowest 5% of requests must answer in under "
                + "p95Ms milliseconds. Call it when the person states a target, for example \"my target is 500 ms\". "
                + "DevBuddy then judges every test against it. Without one it uses " + Target.describe(Target.DEFAULT_P95_MS) + ".");
        this.target = target;
        this.stepUps = stepUps;
        this.sink = sink;
    }

    @Override
    public List<Param> params() {
        return List.of(Param.of("p95Ms", Type.Known.INTEGER, "The target in milliseconds, " + Target.MIN_P95_MS + " to "
                + Target.MAX_P95_MS + ".", true));
    }

    @Override
    protected Map<String, Object> call(Map<String, Object> args) throws ToolException {
        int p95 = integer(args, "p95Ms");
        String why = Target.check(p95);
        if (why != null) throw new ToolException(why);
        target.set(p95, Target.Source.CHAT);
        sink.changed(p95);
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("p95Ms", p95);
        out.put("target", t);
        Map<String, Object> verdicts = new LinkedHashMap<>();
        stepUps.all().forEach((page, levels) -> verdicts.put(page, Verdict.line(levels, p95)));
        if (!verdicts.isEmpty()) out.put("verdicts", verdicts);
        out.put("note", "DevBuddy now judges every test against: " + Target.describe(p95) + ".");
        return out;
    }
}
