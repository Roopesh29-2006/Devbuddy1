package com.proofix.agent.journey;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Live 1-second progress snapshot emitted by {@link JourneyRunner} for SSE streaming to the Web UI.
 */
public record JourneyProgress(
        int elapsedSeconds,
        int totalSeconds,
        long completedJourneys,
        long failedJourneys,
        double currentRps,
        double currentP95Ms) {

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("elapsedSeconds", elapsedSeconds);
        m.put("totalSeconds", totalSeconds);
        m.put("completedJourneys", completedJourneys);
        m.put("failedJourneys", failedJourneys);
        m.put("currentRps", Math.round(currentRps * 10.0) / 10.0);
        m.put("currentP95Ms", Math.round(currentP95Ms * 10.0) / 10.0);
        return m;
    }
}
