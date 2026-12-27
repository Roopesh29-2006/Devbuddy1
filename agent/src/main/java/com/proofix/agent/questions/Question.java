package com.proofix.agent.questions;

import java.util.LinkedHashMap;
import java.util.Map;

/** A question that passed {@link QuestionCheck}. {@code fact}: null only when the AI was given names and no facts. */
public record Question(String id, FactSheet page, String side, String text, String who, Fact fact, Move move) {

    /** What could test it later; only what DevBuddy has. */
    public enum Move {
        MORE_USERS("more users", "Quick Check with more users"),
        FEWER_CONNECTIONS("fewer connections", "Test a setting with fewer database connections"),
        NONE("none", "no test yet");

        final String word;
        public final String text;

        Move(String word, String text) {
            this.word = word;
            this.text = text;
        }

        /** Anything DevBuddy doesn't have is "no test yet". */
        static Move of(String word) {
            for (Move m : values()) if (m.word.equalsIgnoreCase(word == null ? "" : word.strip())) return m;
            return NONE;
        }
    }

    /** A question or a reason of the AI that was not taken, and why. */
    public record Rejected(String page, String side, String text, String fact, String reason) {
        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("page", page);
            m.put("side", side);
            m.put("text", text);
            m.put("fact", fact);
            m.put("reason", reason);
            return m;
        }
    }

    public Map<String, Object> json() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("page", page.page());
        m.put("pageId", page.id());
        m.put("side", side);
        m.put("question", text);
        m.put("who", who);
        m.put("factId", fact == null ? null : fact.id());
        m.put("fact", fact == null ? "none: the AI got page names only" : fact.text());
        m.put("test", move.text);
        return m;
    }
}
