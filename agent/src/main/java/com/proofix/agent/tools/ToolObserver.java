package com.proofix.agent.tools;

import java.util.Map;

/** Sees every tool call and its result (the chat saves them). */
public interface ToolObserver {
    ToolObserver NONE = new ToolObserver() {};

    default void called(String tool, Map<String, Object> args) {}

    default void returned(String tool, Map<String, Object> result) {}
}
