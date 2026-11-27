package com.proofix.agent.tools;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What happens when a tool fails unexpectedly (a bug in DevBuddy, not a {@link ToolException}). The
 * chat's reporter tells the person in one plain line and keeps the details in a local log; the model
 * only ever gets {@link #INTERNAL}: no stack trace, no class name.
 */
public interface CrashReporter {

    /** Called once per crash, before the model gets {@link #internal()}. */
    void crashed(String tool, RuntimeException e);

    /** Without a chat: nothing is reported. */
    CrashReporter NONE = (tool, e) -> { };

    /** The note the model gets with {@code "error": "internal"}. */
    String INTERNAL_NOTE = "Do not call this tool again in this turn. Do not write a report yourself; DevBuddy shows its own results.";

    /** The tool result after a crash. */
    static Map<String, Object> internal() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", "internal");
        m.put("note", INTERNAL_NOTE);
        return m;
    }

    /** What the tool was doing, in plain words ("checking the report"). */
    static String doing(String tool) {
        return switch (tool) {
            case "submit_report" -> "checking the report";
            case "run_stepup" -> "running the test";
            case "run_experiment" -> "running the experiment";
            case "set_target" -> "setting the target";
            case "list_pages", "describe_page" -> "reading the code map";
            case "list_runs", "run_hotspots" -> "reading the saved runs";
            default -> "running one of its tools";
        };
    }
}
