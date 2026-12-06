package com.proofix.runner.angio;

import com.proofix.runner.graph.store.DyeAim;

import java.nio.file.Path;
import java.util.Map;
import java.util.SortedSet;
import java.util.regex.Pattern;

/**
 * The agent's declarative configuration file ({@code -Dotel.config.file}). Traces go to a file
 * as OTLP JSON, one line per export batch, through the agent's own {@code otlp_file/development}
 * exporter. Metrics and logs are off. The dyed methods (from {@link DyeAim}) are added as method
 * instrumentation. Hibernate instrumentation is off (its spans duplicate the JDBC spans). Batches
 * are exported every 500 ms and the queue is large, so fewer spans are dropped under load; drops
 * still show up as untraced requests. A declarative file is used because the agent captures the
 * {@code logging-otlp} exporter's java.util.logging output into its own log, so that output
 * cannot be sent to a file of its own.
 */
public final class AgentConfig {
    private AgentConfig() {}

    /** The declarative config schema this agent version expects. */
    static final String FILE_FORMAT = "1.2";
    static final int SCHEDULE_DELAY_MS = 500;
    static final int MAX_QUEUE = 200_000;
    static final int MAX_BATCH = 4_096;
    /**
     * Share of requests traced, decided per trace so a trace is kept or dropped whole. Tracing
     * every request of a fast N+1 endpoint (100+ spans each, thousands per second) overruns the
     * exporter, which then drops single spans and leaves incomplete traces. Load-side numbers
     * (latency, errors, requests) always cover every request.
     */
    public static final double SAMPLE_RATIO = 0.02;
    /** Bounds of {@code aim --sample}. */
    public static final double MIN_SAMPLE = 0.001;
    public static final double MAX_SAMPLE = 1.0;

    /** Path characters that need no escaping in a file URI or in YAML. */
    private static final Pattern SAFE_PATH = Pattern.compile("[A-Za-z0-9:/._-]+");

    /**
     * For a rate test: traces of a share of requests to {@code traceFile} only (nothing is sent anywhere), no method
     * instrumentation, Hibernate off as above.
     */
    public static String rateYaml(Path traceFile, double sampleRatio) throws AngioException {
        checkSample(sampleRatio);
        String uri = fileUri(traceFile);
        StringBuilder y = new StringBuilder();
        y.append("# Written by DevBuddy for one rate test. Traces go to a local file only.\n");
        y.append("file_format: \"").append(FILE_FORMAT).append("\"\n");
        y.append("resource:\n  attributes:\n    - name: service.name\n      value: devbuddy-target\n");
        y.append("tracer_provider:\n");
        y.append("  sampler:\n    parent_based:\n      root:\n        trace_id_ratio_based:\n          ratio: ")
                .append(sampleRatio).append('\n');
        y.append("  processors:\n    - batch:\n");
        y.append("        schedule_delay: ").append(SCHEDULE_DELAY_MS).append('\n');
        y.append("        max_queue_size: ").append(MAX_QUEUE).append('\n');
        y.append("        max_export_batch_size: ").append(MAX_BATCH).append('\n');
        y.append("        exporter:\n          otlp_file/development:\n");
        y.append("            output_stream: \"").append(uri).append("\"\n");
        y.append("distribution:\n  javaagent:\n    instrumentation:\n      disabled:\n        - hibernate\n");
        return y.toString();
    }

    public static String yaml(DyeAim.Aim aim, Path traceFile) throws AngioException {
        return yaml(aim, traceFile, SAMPLE_RATIO);
    }

    /** The share of requests traced must be in [{@link #MIN_SAMPLE}, {@link #MAX_SAMPLE}]. */
    public static double checkSample(double ratio) throws AngioException {
        if (!(ratio >= MIN_SAMPLE && ratio <= MAX_SAMPLE)) {
            throw new AngioException("--sample must be between " + MIN_SAMPLE + " and " + MAX_SAMPLE + " (got " + ratio + ")");
        }
        return ratio;
    }

    public static String yaml(DyeAim.Aim aim, Path traceFile, double sampleRatio) throws AngioException {
        checkSample(sampleRatio);
        String uri = fileUri(traceFile);
        StringBuilder y = new StringBuilder();
        y.append("# Written by devbuddy-runner angio aim for ").append(aim.method()).append(' ')
                .append(quoteless(aim.path())).append(". Regenerated on every aim.\n");
        y.append("file_format: \"").append(FILE_FORMAT).append("\"\n");
        y.append("resource:\n  attributes:\n    - name: service.name\n      value: angio-target\n");
        y.append("tracer_provider:\n");
        y.append("  sampler:\n    parent_based:\n      root:\n        trace_id_ratio_based:\n          ratio: ")
                .append(sampleRatio).append('\n');
        y.append("  processors:\n    - batch:\n");
        y.append("        schedule_delay: ").append(SCHEDULE_DELAY_MS).append('\n');
        y.append("        max_queue_size: ").append(MAX_QUEUE).append('\n');
        y.append("        max_export_batch_size: ").append(MAX_BATCH).append('\n');
        y.append("        exporter:\n          otlp_file/development:\n");
        y.append("            output_stream: \"").append(uri).append("\"\n");
        // Hibernate spans repeat every JDBC span one for one; off, so the agent keeps up under load.
        y.append("distribution:\n  javaagent:\n    instrumentation:\n      disabled:\n        - hibernate\n");
        y.append("instrumentation/development:\n  java:\n    methods:\n      include:\n");
        for (Map.Entry<String, SortedSet<String>> e : aim.methodsByClass().entrySet()) {
            y.append("        - class: ").append(e.getKey()).append('\n');
            y.append("          methods:\n");
            for (String m : e.getValue()) y.append("            - name: ").append(m).append('\n');
        }
        return y.toString();
    }

    /** {@code file:///C:/x/traces.jsonl}; refused when the path has characters a URI or YAML would need escaped. */
    static String fileUri(Path file) throws AngioException {
        String p = file.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (!SAFE_PATH.matcher(p).matches()) {
            throw new AngioException("the DevBuddy data folder path has spaces or special characters; set -D"
                    + AngioPaths.DATA_PROPERTY + " to a plain path");
        }
        return "file://" + (p.startsWith("/") ? "" : "/") + p;
    }

    /** The endpoint path in the header comment, without characters that could end the comment line. */
    private static String quoteless(String s) {
        return s.replaceAll("[\\r\\n]", "_");
    }
}
