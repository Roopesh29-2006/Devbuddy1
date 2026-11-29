package com.proofix.agent.ui;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Whether DevBuddy is working, and a short line saying on what, for the page: {@code busy {busy, text}} events.
 * Busy from an accepted question or "Test a fix" until the chat loop has finished it ({@link #idle}). While busy,
 * the line follows the chat's own events: "Thinking..." (a question), "Proving fix/x..." (a proof), a level's
 * "Testing 50 users..." (prefixed "Experiment: " or "Proof: " by the run's tag), back to the question or proof
 * when the level is done, and "Waiting for your answer above" while an approval waits.
 * <p>
 * It locks the {@link Events} it emits to, so its state and the event log never disagree.
 */
public final class Busy {

    public static final String THINKING = "Thinking...";
    public static final String WAITING = "Waiting for your answer above";

    private final Events events;
    private boolean busy;
    private String base;
    private String testing;
    private boolean waiting;
    private String shown;

    public Busy(Events events) {
        this.events = events;
        events.watch(this::seen);
    }

    /** DevBuddy starts on something: {@code text} until the chat's events say more. */
    void start(String text) {
        synchronized (events) {
            busy = true;
            base = text;
            testing = null;
            waiting = false;
            show();
        }
    }

    /** The chat loop has finished what it took: idle again. */
    public void idle() {
        synchronized (events) {
            busy = false;
            base = null;
            testing = null;
            waiting = false;
            show();
        }
    }

    public boolean busy() {
        synchronized (events) {
            return busy;
        }
    }

    /** The line shown now (null when idle). */
    public String text() {
        synchronized (events) {
            return busy ? current() : null;
        }
    }

    private String current() {
        return waiting ? WAITING : testing != null ? testing : base;
    }

    /** Called by {@link Events#emit} (holding its lock) with every event but {@code busy}. */
    private void seen(String type, Map<String, Object> e) {
        if (!busy) return;
        switch (type) {
            case "approval" -> waiting = true;
            case "answered" -> waiting = false;
            case "proofStart" -> {
                if (e.get("what") != null) base = "Proving " + e.get("what") + "...";
            }
            case "progress" -> {
                if ("running".equals(e.get("state")) && e.get("users") instanceof Number n) {
                    testing = kind(e.get("tag"), "Testing ") + users(n.intValue()) + "...";
                } else if ("warmup".equals(e.get("state"))) {
                    testing = kind(e.get("tag"), "Warming up") + "...";
                }
            }
            case "level" -> testing = null;
            default -> {
                return;
            }
        }
        show();
    }

    /** "Testing " for a step-up, "Experiment: testing " and "Proof: testing " for the others. */
    static String kind(Object tag, String what) {
        String lower = Character.toLowerCase(what.charAt(0)) + what.substring(1);
        if ("experiment".equals(tag)) return "Experiment: " + lower;
        if ("before".equals(tag) || "after".equals(tag)) return "Proof: " + lower;
        return what;
    }

    private static String users(int n) {
        return n + (n == 1 ? " user" : " users");
    }

    private void show() {
        String now = busy ? current() : null;
        if (java.util.Objects.equals(now, shown) && (now != null) == busy) return;
        shown = now;
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("busy", busy);
        if (now != null) f.put("text", now);
        events.emit("busy", f);
    }
}
