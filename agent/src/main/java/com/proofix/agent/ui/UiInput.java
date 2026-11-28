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

    private final LinkedBlockingQueue<Input> queue = new LinkedBlockingQueue<>();
    private volatile boolean ended;

    /** Queues a question; false when the chat has ended or the text is empty or too long. */
    public boolean ask(String text) {
        if (ended || text == null || text.isBlank() || text.length() > MAX_QUESTION) return false;
        return queue.offer(new Input(text.strip(), null, null));
    }

    /** Queues a proof of {@code ref} (already checked to be a plain branch or commit name). */
    public boolean prove(String ref, String page) {
        if (ended || ref == null || ref.isBlank()) return false;
        return queue.offer(new Input(null, ref.strip(), page == null || page.isBlank() ? null : page.strip()));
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
