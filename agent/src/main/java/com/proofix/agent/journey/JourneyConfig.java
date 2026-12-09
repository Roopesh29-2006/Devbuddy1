package com.proofix.agent.journey;

import com.proofix.agent.settings.ExperimentKnobs;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Configuration for running a multi-step HTTP user journey under concurrent load.
 */
public record JourneyConfig(
        String name,
        String baseUrl,
        List<JourneyStep> steps,
        int virtualUsers,
        int durationSeconds,
        int requestTimeoutMs,
        ExperimentKnobs.OutboundFaultConfig outboundFault) {

    public static final int MAX_VIRTUAL_USERS = 200;
    public static final int MAX_DURATION_SECONDS = 300;
    public static final int DEFAULT_TIMEOUT_MS = 5000;

    public JourneyConfig {
        name = (name == null || name.isBlank()) ? "Multi-step journey" : name.strip();
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        String trimmed = baseUrl.strip();
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        URI uri = URI.create(trimmed);
        if (uri.getScheme() == null || (!uri.getScheme().equalsIgnoreCase("http") && !uri.getScheme().equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("baseUrl must use http or https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("baseUrl must include a host");
        }
        baseUrl = trimmed;
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("journey must have at least one step");
        }
        steps = List.copyOf(steps);
        if (virtualUsers < 1 || virtualUsers > MAX_VIRTUAL_USERS) {
            throw new IllegalArgumentException("virtualUsers must be between 1 and " + MAX_VIRTUAL_USERS);
        }
        if (durationSeconds < 1 || durationSeconds > MAX_DURATION_SECONDS) {
            throw new IllegalArgumentException("durationSeconds must be between 1 and " + MAX_DURATION_SECONDS);
        }
        if (requestTimeoutMs < 100 || requestTimeoutMs > 60_000) {
            throw new IllegalArgumentException("requestTimeoutMs must be between 100 and 60000");
        }
        outboundFault = outboundFault == null ? ExperimentKnobs.OutboundFaultConfig.DISABLED : outboundFault;
    }

    /**
     * Convenience factory: turns a list of strings like {@code ["GET /health", "POST /api/tasks"]}
     * into a runnable multi-step {@link JourneyConfig}.
     */
    public static JourneyConfig fromEndpoints(String name, String baseUrl, List<String> methodAndPaths,
                                              int virtualUsers, int durationSeconds) {
        if (methodAndPaths == null || methodAndPaths.isEmpty()) {
            throw new IllegalArgumentException("methodAndPaths must not be empty");
        }
        List<JourneyStep> parsed = new ArrayList<>();
        for (String entry : methodAndPaths) {
            if (entry == null || entry.isBlank()) continue;
            String s = entry.strip();
            int sp = s.indexOf(' ');
            if (sp > 0) {
                String method = s.substring(0, sp).strip().toUpperCase(Locale.ROOT);
                String path = s.substring(sp + 1).strip();
                parsed.add(JourneyStep.of(method, path));
            } else {
                parsed.add(JourneyStep.of("GET", s));
            }
        }
        return new JourneyConfig(name, baseUrl, parsed, virtualUsers, durationSeconds, DEFAULT_TIMEOUT_MS,
                ExperimentKnobs.OutboundFaultConfig.DISABLED);
    }
}
