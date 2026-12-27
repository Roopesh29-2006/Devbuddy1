package com.proofix.agent.questions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What to ask about any app when the AI can't be reached. They are not about the person's app, and say so. */
final class FixedQuestions {
    private FixedQuestions() {}

    static final String NOTE = "Fixed question, not from your app.";

    private static Map<String, Object> one(String side, String question, String who, Question.Move move) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fixed", true);
        m.put("side", side);
        m.put("question", question);
        m.put("who", who);
        m.put("fact", NOTE);
        m.put("measured", NOTE + " Nothing was measured for it.");
        m.put("test", move.text);
        m.put("toTry", List.of());
        m.put("tryLines", List.of());
        return m;
    }

    static final List<Map<String, Object>> ALL = List.of(
            one("other users", "What happens when a crowd opens the same page at the same time?", "Everyone who is waiting for that page.", Question.Move.MORE_USERS),
            one("database", "What happens when only half of the database connections are left?", "Everyone whose page needs the database.", Question.Move.FEWER_CONNECTIONS),
            one("database", "What happens when the database answers much more slowly than today?", "Everyone whose page needs the database.", Question.Move.NONE));
}
