package com.proofix.agent.ui;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * What the person typed in the page, in order, for the chat loop: questions from {@code /ask}, and the end
 * ({@code /exit}, or the terminal's Ctrl+C) as {@link #take()} returning null.
 */
public final class UiInput {

    /** A question at most this long (the page's input box has the same limit). */
    public static final int MAX_QUESTION = 2_000;
    private static final String END = "\u0000end";

    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private volatile boolean ended;

    /** Queues a question; false when the chat has ended or the text is empty or too long. */
    public boolean ask(String text) {
        if (ended || text == null || text.isBlank() || text.length() > MAX_QUESTION) return false;
        return queue.offer(text.strip());
    }

    public void end() {
        ended = true;
        queue.offer(END);
    }

    public boolean ended() {
        return ended;
    }

    /** The next question, waiting for one; null when the chat ends. */
    public String take() {
        try {
            String q = queue.take();
            return q.equals(END) ? null : q;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
