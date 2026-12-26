package com.proofix.agent.polyglot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * What a started app prints, on its way to the log file and the page. While a test account is in use its password and
 * cookies are blanked out first. During the login the lines wait in memory: the app may print a cookie before DevBuddy
 * has its answer and knows the cookie.
 */
final class AppLog {

    /** An app that prints more than this during a login doesn't fill the memory. */
    static final int MOST_WAITING = 20_000;

    private final Consumer<String> out;
    private final Runnable flush;
    private Runnable atEnd = () -> { };
    private UnaryOperator<String> clean = UnaryOperator.identity();
    private List<String> waiting;
    private boolean ended;

    AppLog(Consumer<String> out, Runnable flush) {
        this.out = out;
        this.flush = flush;
    }

    synchronized void line(String line) {
        if (waiting == null) {
            out.accept(clean.apply(line));
            return;
        }
        waiting.add(line);
        if (waiting.size() > MOST_WAITING) out.accept(clean.apply(waiting.remove(0)));
    }

    /** {@code atEnd}: run when the app has printed its last line; until then a secret must stay known here. False when it has. */
    synchronized boolean clean(UnaryOperator<String> by, Runnable atEnd) {
        if (ended) return false;
        clean = by;
        this.atEnd = atEnd;
        return true;
    }

    synchronized void end() {
        go();
        ended = true;
        atEnd.run();
        clean = UnaryOperator.identity();
        atEnd = () -> { };
    }

    /** From now on lines wait until {@link #go}. */
    synchronized void hold() {
        if (waiting == null) waiting = new ArrayList<>();
    }

    synchronized void go() {
        if (waiting == null) return;
        List<String> lines = waiting;
        waiting = null;
        for (String l : lines) out.accept(clean.apply(l));
        flush.run();
    }
}
