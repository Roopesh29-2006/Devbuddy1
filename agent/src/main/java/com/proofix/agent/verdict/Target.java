package com.proofix.agent.verdict;

/**
 * The chat's response-time target: the slowest 5% of requests (p95) under {@link #p95Ms()} ms.
 * Default {@value #DEFAULT_P95_MS} ms; set by {@code --target-p95-ms} or by the {@code set_target}
 * tool when the person states one. Our code, not the model, judges every level against it.
 */
public final class Target {

    public static final int DEFAULT_P95_MS = com.proofix.agent.Thresholds.DEFAULT_TARGET_P95_MS;
    public static final int MIN_P95_MS = com.proofix.agent.Thresholds.MIN_TARGET_P95_MS;
    public static final int MAX_P95_MS = com.proofix.agent.Thresholds.MAX_TARGET_P95_MS;

    /** Where the value came from: the default, {@code --target-p95-ms}, set_target in the chat, or the saved chat. */
    public enum Source { DEFAULT, OPTION, CHAT, SAVED }

    private int p95Ms;
    private Source source;

    public Target() {
        this(DEFAULT_P95_MS, Source.DEFAULT);
    }

    public Target(int p95Ms, Source source) {
        String why = check(p95Ms);
        if (why != null) throw new IllegalArgumentException(why);
        this.p95Ms = p95Ms;
        this.source = source;
    }

    /** Null when {@code p95Ms} is allowed, else the reason. */
    public static String check(long p95Ms) {
        return p95Ms < MIN_P95_MS || p95Ms > MAX_P95_MS
                ? "the target must be between " + MIN_P95_MS + " and " + MAX_P95_MS + " ms" : null;
    }

    public synchronized int p95Ms() {
        return p95Ms;
    }

    public synchronized Source source() {
        return source;
    }

    public synchronized void set(int p95Ms, Source source) {
        String why = check(p95Ms);
        if (why != null) throw new IllegalArgumentException(why);
        this.p95Ms = p95Ms;
        this.source = source;
    }

    /** "slowest 5% under 1000 ms" */
    public synchronized String describe() {
        return describe(p95Ms);
    }

    public static String describe(int p95Ms) {
        return "slowest 5% under " + p95Ms + " ms";
    }
}
