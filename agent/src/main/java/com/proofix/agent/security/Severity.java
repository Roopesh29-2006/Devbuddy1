package com.proofix.agent.security;

/** How bad a security finding is, the worst first. */
public enum Severity {
    CRITICAL, HIGH, MEDIUM, LOW, UNKNOWN;

    static Severity of(String s) {
        for (Severity v : values()) if (v.name().equals(s)) return v;
        return UNKNOWN;
    }

    /** Shown without {@code --all}. An unrated problem counts too: it may be a bad one. */
    boolean urgent() {
        return this == CRITICAL || this == HIGH || this == UNKNOWN;
    }
}
