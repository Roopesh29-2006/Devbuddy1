package com.proofix.agent.model;

import com.google.genai.errors.ApiException;
import com.proofix.agent.chats.Redact;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Turns a failed model call into one plain, redacted line and an exit code. The whole cause
 * chain is searched (the real call arrives wrapped, e.g. in a plain RuntimeException): Google's
 * {@link ApiException} gives the HTTP code, status and Google's own message; without one, the
 * root exception's type and message are used. Every line passes {@link Redact}, so the key and
 * absolute paths can never appear.
 */
public final class ModelErrors {
    private ModelErrors() {}

    public enum Kind { KEY_INVALID, MODEL_NOT_FOUND, BAD_REQUEST, RATE_LIMITED, UNAVAILABLE, OTHER }

    /** {@code line} is the plain reason, without the "chat is saved" part. */
    public record Failure(Kind kind, int httpCode, String line) {
        public int exitCode() {
            return switch (kind) {
                case KEY_INVALID, MODEL_NOT_FOUND -> 2;
                case RATE_LIMITED, UNAVAILABLE -> 5;
                case BAD_REQUEST, OTHER -> 1;
            };
        }
    }

    static final int MAX_MESSAGE = com.proofix.agent.Thresholds.MAX_ERROR_MESSAGE;

    public static Failure classify(Throwable t, String model, Redact redact) {
        ApiException api = find(t, ApiException.class);
        RetryingLlm.ModelUnavailableException down = find(t, RetryingLlm.ModelUnavailableException.class);
        if (api == null) {
            if (down != null) {
                return switch (down.reason()) {
                    case RATE_LIMITED -> new Failure(Kind.RATE_LIMITED, 0, RATE_LIMITED_LINE);
                    case TIMED_OUT -> new Failure(Kind.UNAVAILABLE, 0, TIMED_OUT_LINE);
                    case SERVER_ERROR -> new Failure(Kind.UNAVAILABLE, 0, UNAVAILABLE_LINE);
                };
            }
            Throwable root = root(t);
            String msg = clean(root.getMessage(), redact);
            return new Failure(Kind.OTHER, 0, "DevBuddy stopped unexpectedly: " + root.getClass().getSimpleName()
                    + (msg.isEmpty() ? "" : ": " + msg));
        }
        int code = api.code();
        String status = clean(api.status(), redact);
        String google = clean(api.message(), redact);
        String http = "HTTP " + code + (status.isEmpty() ? "" : " " + status);
        String lower = (google + " " + status).toLowerCase(Locale.ROOT);
        if (code == 401 || code == 403 || (code == 400 && (lower.contains("api_key_invalid") || lower.contains("api key not valid")
                || lower.contains("api key expired")))) {
            return new Failure(Kind.KEY_INVALID, code, "Gemini rejected the key in GOOGLE_API_KEY (" + http
                    + (google.isEmpty() ? "" : ": " + google) + ")");
        }
        if (code == 404) {
            return new Failure(Kind.MODEL_NOT_FOUND, code, "Gemini has no model " + clean(model, redact) + " for this key (" + http
                    + "); try --model gemini-flash-latest or --model gemini-flash-lite-latest");
        }
        if (code == 429) return new Failure(Kind.RATE_LIMITED, code, RATE_LIMITED_LINE);
        if (code >= 500) return new Failure(Kind.UNAVAILABLE, code, UNAVAILABLE_LINE + " (" + http + ")");
        return new Failure(Kind.BAD_REQUEST, code, "Gemini refused the request (" + http + ")"
                + (google.isEmpty() ? "" : ": " + google) + " (" + api.getClass().getSimpleName() + ")");
    }

    public static final String RATE_LIMITED_LINE = "Gemini is rate-limiting your key";
    public static final String UNAVAILABLE_LINE = "Gemini is not answering right now (server errors)";
    public static final String TIMED_OUT_LINE = "Gemini did not answer in time";

    /** The cause chain with stack frames, every message redacted (for --debug). */
    public static String trace(Throwable t, Redact redact) {
        StringBuilder s = new StringBuilder();
        Set<Throwable> seen = new HashSet<>();
        boolean first = true;
        for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
            s.append(first ? "" : "Caused by: ").append(c.getClass().getName());
            String m = c.getMessage() == null ? null : redact.text(c.getMessage());
            if (m != null) s.append(": ").append(m);
            s.append('\n');
            for (StackTraceElement e : c.getStackTrace()) s.append("\tat ").append(e).append('\n');
            first = false;
        }
        return s.toString();
    }

    static String clean(String s, Redact redact) {
        if (s == null) return "";
        String one = redact.text(s).replaceAll("\\s+", " ").strip();
        return one.length() > MAX_MESSAGE ? one.substring(0, MAX_MESSAGE) + "..." : one;
    }

    static Throwable root(Throwable t) {
        Throwable r = t;
        Set<Throwable> seen = new HashSet<>();
        while (r.getCause() != null && seen.add(r)) r = r.getCause();
        return r;
    }

    static <T extends Throwable> T find(Throwable t, Class<T> type) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
            if (type.isInstance(c)) return type.cast(c);
        }
        return null;
    }
}
