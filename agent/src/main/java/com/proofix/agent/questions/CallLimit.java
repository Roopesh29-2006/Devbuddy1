package com.proofix.agent.questions;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import io.reactivex.rxjava3.core.Scheduler;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Counts every request that is really sent to the AI, also one that failed or gave no answer, and stops before one too
 * many. The model must not repeat requests by itself (see {@code DevBuddyAgent.geminiOnce}).
 */
final class CallLimit {

    static final int MOST = 10;
    static final Duration ONE_CALL = Duration.ofSeconds(30);

    private final BaseLlm model;
    private final Scheduler timer;
    private int calls;
    private int answered;
    private long tokens;
    private int counted;

    CallLimit(BaseLlm model, Scheduler timer) {
        this.model = model;
        this.timer = timer;
    }

    int calls() {
        return calls;
    }

    int left() {
        return MOST - calls;
    }

    long tokens() {
        return tokens;
    }

    /** False when Google left the tokens out of an answer, or a request got no answer: the real number is higher. */
    boolean tokensComplete() {
        return counted == calls;
    }

    /** The answer's text. */
    String call(LlmRequest request) {
        if (left() <= 0) throw new IllegalStateException("no AI calls left");
        calls++;
        List<LlmResponse> all = model.generateContent(request, false).toList().timeout(ONE_CALL.toMillis(), TimeUnit.MILLISECONDS, timer).blockingGet();
        answered++;
        StringBuilder text = new StringBuilder();
        long used = -1;
        for (LlmResponse r : all) {
            r.content().flatMap(c -> c.parts()).ifPresent(parts -> parts.stream().filter(p -> !p.thought().orElse(false)).forEach(p -> p.text().ifPresent(text::append)));
            used = Math.max(used, r.usageMetadata().flatMap(GenerateContentResponseUsageMetadata::totalTokenCount).orElse(-1));
        }
        if (used >= 0) {
            tokens += used;
            counted++;
        }
        return text.toString();
    }

    int answered() {
        return answered;
    }
}
