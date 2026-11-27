package com.proofix.agent.model;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.errors.ApiException;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;

import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Wraps the model: on a 429 (rate limit), a 5xx from the model API, or a call that gives no
 * answer within {@link #CALL_TIMEOUT}, it tries again, at most {@link #RETRIES} times, waiting
 * {@link #WAITS} (growing, bounded) through the injected {@link Sleeper} (tests use one that only
 * moves a fake clock) and printing one line per retry. The time limit runs on the injected
 * {@link Scheduler} (tests use a TestScheduler, so nothing really waits). When every try fails it
 * throws {@link ModelUnavailableException}; the chat then saves and stops cleanly. Other errors
 * pass through unchanged.
 */
public final class RetryingLlm extends BaseLlm {

    public static final int RETRIES = com.proofix.agent.Thresholds.MODEL_RETRIES;
    public static final List<Duration> WAITS = com.proofix.agent.Thresholds.MODEL_RETRY_WAITS;
    /** One model call may take at most this long. */
    public static final Duration CALL_TIMEOUT = com.proofix.agent.Thresholds.MODEL_CALL_TIMEOUT;

    /** Waits between tries. */
    public interface Sleeper {
        Sleeper REAL = d -> Thread.sleep(d);

        void sleep(Duration d) throws InterruptedException;
    }

    /** Why the model API is unavailable. */
    public enum Reason { RATE_LIMITED, SERVER_ERROR, TIMED_OUT }

    /** The model API kept failing (429, 5xx) or kept not answering in time. */
    public static final class ModelUnavailableException extends RuntimeException {
        private final Reason reason;

        public ModelUnavailableException(Reason reason, String message, Throwable last) {
            super(message, last);
            this.reason = reason;
        }

        public ModelUnavailableException(boolean rateLimited, int code, Throwable last) {
            this(rateLimited ? Reason.RATE_LIMITED : Reason.SERVER_ERROR,
                    "the model API answered " + code + " " + (RETRIES + 1) + " times", last);
        }

        public Reason reason() {
            return reason;
        }

        public boolean rateLimited() {
            return reason == Reason.RATE_LIMITED;
        }
    }

    /** "Gemini is busy, retrying in 2 s (attempt 1 of 3)..." */
    public static String busyLine(Duration wait, int attempt) {
        return "Gemini is busy, retrying in " + wait.toSeconds() + " s (attempt " + attempt + " of " + RETRIES + ")...";
    }

    /** "Gemini did not answer in 90 s, retrying in 2 s (attempt 1 of 3)..." */
    public static String timeoutLine(Duration wait, int attempt) {
        return "Gemini did not answer in " + CALL_TIMEOUT.toSeconds() + " s, retrying in " + wait.toSeconds() + " s (attempt "
                + attempt + " of " + RETRIES + ")...";
    }

    private final BaseLlm delegate;
    private final Sleeper sleeper;
    private final Scheduler timer;
    private final PrintStream notices;

    public RetryingLlm(BaseLlm delegate, Sleeper sleeper) {
        this(delegate, sleeper, Schedulers.computation(), null);
    }

    /** {@code notices} (or null) gets one line per retry. */
    public RetryingLlm(BaseLlm delegate, Sleeper sleeper, Scheduler timer, PrintStream notices) {
        super(delegate.model());
        this.delegate = delegate;
        this.sleeper = sleeper;
        this.timer = timer;
        this.notices = notices;
    }

    /** 429 or 5xx (also when wrapped). */
    static ApiException retryable(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ApiException a && (a.code() == 429 || a.code() >= 500)) return a;
            if (c.getCause() == c) break;
        }
        return null;
    }

    static boolean timedOut(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof TimeoutException) return true;
            if (c.getCause() == c) break;
        }
        return false;
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
        return Flowable.defer(() -> {
            for (int attempt = 0; ; attempt++) {
                try {
                    List<LlmResponse> responses = delegate.generateContent(request, stream).toList()
                            .timeout(CALL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS, timer).blockingGet();
                    return Flowable.fromIterable(responses);
                } catch (RuntimeException e) {
                    boolean late = timedOut(e);
                    ApiException a = late ? null : retryable(e);
                    if (!late && a == null) throw e;
                    if (attempt >= RETRIES) {
                        if (late) {
                            throw new ModelUnavailableException(Reason.TIMED_OUT, "the model API did not answer within "
                                    + CALL_TIMEOUT.toSeconds() + " s, " + (RETRIES + 1) + " times", e);
                        }
                        throw new ModelUnavailableException(a.code() == 429, a.code(), a);
                    }
                    Duration wait = WAITS.get(attempt);
                    if (notices != null) {
                        notices.println(late ? timeoutLine(wait, attempt + 1) : busyLine(wait, attempt + 1));
                        notices.flush();
                    }
                    sleeper.sleep(wait);
                }
            }
        });
    }

    @Override
    public BaseLlmConnection connect(LlmRequest request) {
        return delegate.connect(request);
    }
}
