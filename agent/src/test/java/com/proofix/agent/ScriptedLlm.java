package com.proofix.agent;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.reactivex.rxjava3.core.Flowable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * A scripted model behind ADK's own model extension point ({@link BaseLlm}): each call to the
 * model takes the next step (a text reply, tool calls, or an error). No network, no real AI.
 * Every request is kept so tests can check what the model would have been sent.
 */
public final class ScriptedLlm extends BaseLlm {

    private final Deque<Function<LlmRequest, LlmResponse>> steps = new ArrayDeque<>();
    public final List<LlmRequest> requests = new ArrayList<>();

    public ScriptedLlm() {
        super("scripted-model");
    }

    public ScriptedLlm reply(String text) {
        steps.add(r -> response(Part.fromText(text)));
        return this;
    }

    public ScriptedLlm call(String tool, Map<String, Object> args) {
        steps.add(r -> response(Part.builder().functionCall(FunctionCall.builder().name(tool).args(args).build()).build()));
        return this;
    }

    /** A step that builds its tool call from the last tool result (e.g. to cite a run id it returned). */
    public ScriptedLlm callWith(String tool, Function<Map<String, Object>, Map<String, Object>> argsFromLastResult) {
        steps.add(r -> response(Part.builder().functionCall(FunctionCall.builder().name(tool)
                .args(argsFromLastResult.apply(lastToolResult(r))).build()).build()));
        return this;
    }

    /** A call that never answers (the time limit has to end it). */
    public ScriptedLlm hang() {
        steps.add(r -> NEVER);
        return this;
    }

    /** Marker for {@link #hang()}. */
    private static final LlmResponse NEVER = LlmResponse.builder().build();

    public ScriptedLlm fail(RuntimeException e) {
        steps.add(r -> {
            throw e;
        });
        return this;
    }

    public int left() {
        return steps.size();
    }

    static LlmResponse response(Part part) {
        return LlmResponse.builder().content(Content.builder().role("model").parts(List.of(part)).build()).build();
    }

    /** The response of the last tool call in the request's history. */
    public static Map<String, Object> lastToolResult(LlmRequest r) {
        List<Content> contents = r.contents();
        for (int i = contents.size() - 1; i >= 0; i--) {
            for (Part p : contents.get(i).parts().orElse(List.of())) {
                Optional<FunctionResponse> fr = p.functionResponse();
                if (fr.isPresent()) return fr.get().response().orElse(Map.of());
            }
        }
        return Map.of();
    }

    /** Everything a request carries as text (the instruction aside): user turns, tool calls and results. */
    public static String contentsText(LlmRequest r) {
        StringBuilder s = new StringBuilder();
        for (Content c : r.contents()) {
            for (Part p : c.parts().orElse(List.of())) {
                p.text().ifPresent(t -> s.append(t).append('\n'));
                p.functionCall().ifPresent(f -> s.append(f.name().orElse("")).append(f.args().orElse(Map.of())).append('\n'));
                p.functionResponse().ifPresent(f -> s.append(f.name().orElse("")).append(f.response().orElse(Map.of())).append('\n'));
            }
        }
        return s.toString();
    }

    @Override
    public synchronized Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        requests.add(request);
        Function<LlmRequest, LlmResponse> step = steps.poll();
        if (step == null) return Flowable.just(response(Part.fromText("(script ended)")));
        LlmResponse r = step.apply(request);
        return r == NEVER ? Flowable.never() : Flowable.just(r);
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
        throw new UnsupportedOperationException("no live connection in tests");
    }
}
