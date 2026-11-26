package com.proofix.agent;

import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * The Gemini API key, read only from {@value #ENV} (the variable Google ADK's Gemini docs use).
 * The value is never printed, logged or saved: it is handed to the Gemini client and nowhere
 * else, and {@link #toString()} hides it so it cannot slip into a message by accident. Only the
 * variable's NAME appears in output and in saved chats.
 */
public final class ApiKey {

    public static final String ENV = "GOOGLE_API_KEY";

    /** The one line printed when the variable is missing or empty. */
    public static final String MISSING = "chat: set " + ENV + " to your Gemini API key (it is read only from that variable,"
            + " never shown and never saved).";

    private final String value;

    private ApiKey(String value) {
        this.value = value;
    }

    /** Empty when the variable is unset or blank. */
    public static Optional<ApiKey> read(UnaryOperator<String> env) {
        String v = env.apply(ENV);
        return v == null || v.isBlank() ? Optional.empty() : Optional.of(new ApiKey(v.strip()));
    }

    /** For the Gemini client only. */
    String value() {
        return value;
    }

    @Override
    public String toString() {
        return ENV + "=[hidden]";
    }
}
