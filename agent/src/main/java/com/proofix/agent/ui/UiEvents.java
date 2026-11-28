package com.proofix.agent.ui;

import java.util.Map;

/** Where the chat sends what the DevBuddy page shows (one event: a type and its JSON fields). */
public interface UiEvents {
    void emit(String type, Map<String, Object> fields);
}
