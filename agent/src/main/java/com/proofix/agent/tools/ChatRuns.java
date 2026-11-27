package com.proofix.agent.tools;

import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The runs this chat made: every run id of its {@code run_stepup} and {@code run_experiment}
 * results, filled as they return and from the saved chat on {@code --resume}. Every other saved run
 * is history from an earlier chat: it may be mentioned with its date, never used as evidence.
 *
 * <p>A run's <b>session</b> is the step-up it belongs to: the run id without its
 * {@code -users-NNN} level suffix (a single test is its own session). Levels compare only within one
 * session.
 */
public final class ChatRuns {

    private static final Pattern LEVEL = Pattern.compile("^(.+)-users-\\d{3}$");

    private final Set<String> runIds = new LinkedHashSet<>();
    private final ZoneId zone;

    public ChatRuns(ZoneId zone) {
        this.zone = zone;
    }

    /** For chat --check and tests: no runs, UTC. */
    public ChatRuns() {
        this(ZoneId.of("UTC"));
    }

    public ZoneId zone() {
        return zone;
    }

    /** Records the run ids of a {@code run_stepup} or {@code run_experiment} result. */
    public synchronized void add(Map<?, ?> result) {
        collect(result);
    }

    private void collect(Object o) {
        if (o instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (k.equals("runId") && e.getValue() instanceof String id) runIds.add(id);
                else if ((k.equals("runIds") || k.endsWith("RunIds")) && e.getValue() instanceof List<?> l) {
                    for (Object x : l) if (x instanceof String id) runIds.add(id);
                } else collect(e.getValue());
            }
        } else if (o instanceof List<?> l) {
            for (Object x : l) collect(x);
        }
    }

    public synchronized boolean fromThisChat(String runId) {
        return runId != null && runIds.contains(runId);
    }

    public synchronized Set<String> all() {
        return Set.copyOf(runIds);
    }

    /** The step-up session of a run id (the id itself for a single test). */
    public static String session(String runId) {
        if (runId == null) return null;
        Matcher m = LEVEL.matcher(runId);
        return m.matches() ? m.group(1) : runId;
    }
}
