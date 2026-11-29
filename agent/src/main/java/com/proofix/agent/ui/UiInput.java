package com.proofix.agent.ui;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * What the person asked for in the page, in order, for the chat loop: questions from {@code /ask}, proofs
 * from {@code /prove} ("Test a fix"), and the end ({@code /exit}, or the terminal's Ctrl+C) as {@link #take()}
 * returning null.
 */
public final class UiInput {

    /** A question at most this long (the page's input box has the same limit). */
    public static final int MAX_QUESTION = 2_000;

    /** One thing to do: a question, or a proof of {@code ref} (on {@code page}, or null: the latest step-up's page). */
    public record Input(String question, String proveRef, String provePage) {
        public boolean isProof() {
            return proveRef != null;
        }
    }

    private static final Input END = new Input(null, null, null);

    /** What became of a question or proof the page sent. */
    public enum Taken { ACCEPTED, ENDED, BUSY, INVALID }

    /** Why a busy DevBuddy took nothing (409): one thing at a time. */
    public static final String BUSY_WHY = "DevBuddy is still working on your last request; wait until it is done";

    private final LinkedBlockingQueue<Input> queue = new LinkedBlockingQueue<>();
    private final Busy busy;
    private volatile boolean ended;

    /** {@code busy}: one thing at a time; taken from accepting it until {@link #idle()}. */
    public UiInput(Busy busy) {
        this.busy = busy;
    }

    /** Queues a question when DevBuddy is idle (the text 1 to {@value #MAX_QUESTION} characters). */
    public synchronized Taken ask(String text) {
        if (ended) return Taken.ENDED;
        if (text == null || text.isBlank() || text.length() > MAX_QUESTION) return Taken.INVALID;
        if (busy.busy()) return Taken.BUSY;
        busy.start(Busy.THINKING);
        queue.offer(new Input(text.strip(), null, null));
        return Taken.ACCEPTED;
    }

    /** Queues a proof of {@code ref} (already checked to be a plain branch or commit name) when DevBuddy is idle. */
    public synchronized Taken prove(String ref, String page) {
        if (ended) return Taken.ENDED;
        if (ref == null || ref.isBlank()) return Taken.INVALID;
        if (busy.busy()) return Taken.BUSY;
        busy.start("Proving " + ref.strip() + "...");
        queue.offer(new Input(null, ref.strip(), page == null || page.isBlank() ? null : page.strip()));
        return Taken.ACCEPTED;
    }

    /** The chat loop has finished what it took: the page may send the next. */
    public void idle() {
        busy.idle();
    }

    public void end() {
        ended = true;
        queue.offer(END);
    }

    public boolean ended() {
        return ended;
    }

    /** The next thing to do, waiting for one; null when the chat ends. */
    public Input take() {
        try {
            Input i = queue.take();
            return i == END ? null : i;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
