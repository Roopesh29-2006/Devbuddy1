package com.proofix.agent.model;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.errors.ApiException;
import io.reactivex.rxjava3.core.Flowable;

import java.time.Duration;
import java.util.List;

/**
 * Wraps the model: on a 429 (rate limit) or a 5xx from the model API it tries again, at most
 * {@link #RETRIES} times, waiting {@link #WAITS} (growing, bounded) through the injected
 * {@link Sleeper} (tests use one that only moves a fake clock). When every try fails it throws
 * {@link ModelUnavailableException}; the chat then saves and stops cleanly. Other errors pass
 * through unchanged.
 */
public final class RetryingLlm extends BaseLlm {

    public static final int RETRIES = 3;
    public static final List<Duration> WAITS = List.of(Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8));

    /** Waits between tries. */
    public interface Sleeper {
        Sleeper REAL = d -> Thread.sleep(d);

        void sleep(Duration d) throws InterruptedException;
    }

    /** The model API kept failing; {@code rateLimited} when it was 429. */
    public static final class ModelUnavailableException extends RuntimeException {
        private final boolean rateLimited;

        public ModelUnavailableException(boolean rateLimited, int code, Throwable last) {
            super("the model API answered " + code + " " + (RETRIES + 1) + " times", last);
            this.rateLimited = rateLimited;
        }

        public boolean rateLimited() {
            return rateLimited;
        }
    }

    private final BaseLlm delegate;
    private final Sleeper sleeper;

    public RetryingLlm(BaseLlm delegate, Sleeper sleeper) {
        super(delegate.model());
        this.delegate = delegate;
        this.sleeper = sleeper;
    }

    /** 429 or 5xx (also when wrapped). */
    static ApiException retryable(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ApiException a && (a.code() == 429 || a.code() >= 500)) return a;
            if (c.getCause() == c) break;
        }
        return null;
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        return Flowable.defer(() -> {
            for (int attempt = 0; ; attempt++) {
                try {
                    List<LlmResponse> responses = delegate.generateContent(request, stream).toList().blockingGet();
                    return Flowable.fromIterable(responses);
                } catch (RuntimeException e) {
                    ApiException a = retryable(e);
                    if (a == null) throw e;
                    if (attempt >= RETRIES) throw new ModelUnavailableException(a.code() == 429, a.code(), a);
                    sleeper.sleep(WAITS.get(attempt));
                }
            }
        });
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
        return delegate.connect(request);
    }
}
