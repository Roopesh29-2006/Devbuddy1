package com.proofix.agent.settings;

import com.proofix.agent.app.AppController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Expanded experiment knobs beyond database connection pool size:
 * <ul>
 *   <li>{@link KnobKind#DB_POOL_SIZE}: database connection pool size</li>
 *   <li>{@link KnobKind#SERVER_THREAD_POOL}: server thread pool / worker count (Tomcat, Uvicorn, Node, Go)</li>
 *   <li>{@link KnobKind#REQUEST_DB_TIMEOUT}: request and database connection timeout (ms)</li>
 *   <li>{@link KnobKind#OUTBOUND_LATENCY_SIM}: simulated slow outbound dependency latency and fault hook</li>
 * </ul>
 * Keeps {@link Settings} untouched for v1 chat compatibility while giving the UI and runners a
 * structured, stack-aware preset catalog and {@link AppController.Start} builder.
 */
public final class ExperimentKnobs {
    private ExperimentKnobs() {}

    public static final String ENV_OUTBOUND_DELAY_MS = "DEVBUDDY_SIMULATED_OUTBOUND_DELAY_MS";
    public static final String ENV_OUTBOUND_JITTER_MS = "DEVBUDDY_SIMULATED_OUTBOUND_JITTER_MS";
    public static final String ENV_OUTBOUND_ERROR_RATE = "DEVBUDDY_SIMULATED_OUTBOUND_ERROR_RATE";
    public static final String ENV_OUTBOUND_HOST = "DEVBUDDY_SIMULATED_OUTBOUND_HOST";
    public static final String HEADER_OUTBOUND_DELAY_MS = "X-DevBuddy-Simulated-Delay-Ms";

    public enum KnobKind {
        DB_POOL_SIZE,
        SERVER_THREAD_POOL,
        REQUEST_DB_TIMEOUT,
        OUTBOUND_LATENCY_SIM
    }

    /** Preset definition for one tunable experiment knob. */
    public record KnobSpec(
            KnobKind kind,
            String id,
            String label,
            String description,
            String unit,
            String placeholder,
            List<String> envVars,
            int defaultValue,
            int minValue,
            int maxValue,
            List<Integer> presets) {

        public KnobSpec {
            envVars = List.copyOf(envVars);
            presets = List.copyOf(presets);
        }

        /** Returns null when {@code value} is within bounds, or a plain-English validation error. */
        public String validate(int value) {
            if (value < minValue || value > maxValue) {
                return label + " must be between " + minValue + " and " + maxValue + " " + unit;
            }
            return null;
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", kind.name());
            m.put("id", id);
            m.put("label", label);
            m.put("description", description);
            m.put("unit", unit);
            m.put("placeholder", "{" + placeholder + "}");
            m.put("envVars", envVars);
            m.put("defaultValue", defaultValue);
            m.put("minValue", minValue);
            m.put("maxValue", maxValue);
            m.put("presets", presets);
            return m;
        }
    }

    /**
     * Clean hook/config for simulating slow or flaky outbound dependencies (e.g., third-party HTTP APIs).
     * Can be passed to the app via environment variables ({@link #toEnv()}) or applied in-process by
     * load/journey runners ({@link #sampleDelayMs(Random)}, {@link #shouldFail(Random)}).
     */
    public record OutboundFaultConfig(
            boolean enabled,
            int delayMs,
            int jitterMs,
            double errorRate,
            String targetHostPattern) {

        public static final OutboundFaultConfig DISABLED = new OutboundFaultConfig(false, 0, 0, 0.0, "*");

        public OutboundFaultConfig {
            if (delayMs < 0 || delayMs > 30_000) {
                throw new IllegalArgumentException("delayMs must be between 0 and 30000");
            }
            if (jitterMs < 0 || jitterMs > 10_000) {
                throw new IllegalArgumentException("jitterMs must be between 0 and 10000");
            }
            if (errorRate < 0.0 || errorRate > 1.0 || Double.isNaN(errorRate)) {
                throw new IllegalArgumentException("errorRate must be between 0.0 and 1.0");
            }
            targetHostPattern = (targetHostPattern == null || targetHostPattern.isBlank()) ? "*" : targetHostPattern.strip();
        }

        public static OutboundFaultConfig ofDelay(int delayMs) {
            return new OutboundFaultConfig(delayMs > 0, delayMs, Math.min(delayMs / 5, 500), 0.0, "*");
        }

        /** Environment variables injected into the app process when enabled. */
        public Map<String, String> toEnv() {
            if (!enabled) return Map.of();
            Map<String, String> env = new LinkedHashMap<>();
            env.put(ENV_OUTBOUND_DELAY_MS, Integer.toString(delayMs));
            env.put(ENV_OUTBOUND_JITTER_MS, Integer.toString(jitterMs));
            env.put(ENV_OUTBOUND_ERROR_RATE, String.format(Locale.ROOT, "%.4f", errorRate));
            env.put(ENV_OUTBOUND_HOST, targetHostPattern);
            return Collections.unmodifiableMap(env);
        }

        /** Samples a concrete delay in milliseconds (base +/- jitter, clamped to >= 0). */
        public int sampleDelayMs(Random rng) {
            if (!enabled || delayMs <= 0) return 0;
            if (jitterMs <= 0 || rng == null) return delayMs;
            int offset = rng.nextInt(jitterMs * 2 + 1) - jitterMs;
            return Math.max(0, delayMs + offset);
        }

        /** Returns true if a simulated outbound dependency failure should trigger on this call. */
        public boolean shouldFail(Random rng) {
            if (!enabled || errorRate <= 0.0) return false;
            if (errorRate >= 1.0) return true;
            return rng != null && rng.nextDouble() < errorRate;
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("enabled", enabled);
            m.put("delayMs", delayMs);
            m.put("jitterMs", jitterMs);
            m.put("errorRate", errorRate);
            m.put("targetHostPattern", targetHostPattern);
            m.put("env", toEnv());
            return m;
        }
    }

    /**
     * A concrete set of experiment knob values and optional outbound fault simulation, convertible to
     * an {@link AppController.Start} for restarting an app under test.
     */
    public record ExperimentProfile(Map<KnobKind, Integer> values, OutboundFaultConfig outboundFault) {

        public ExperimentProfile {
            Map<KnobKind, Integer> copy = new EnumMap<>(KnobKind.class);
            if (values != null) copy.putAll(values);
            values = Collections.unmodifiableMap(copy);
            outboundFault = outboundFault == null ? OutboundFaultConfig.DISABLED : outboundFault;
        }

        public static ExperimentProfile empty() {
            return new ExperimentProfile(Map.of(), OutboundFaultConfig.DISABLED);
        }

        /** Validates every configured knob value; returns an empty list when all values are valid. */
        public List<String> validateAll() {
            List<String> problems = new ArrayList<>();
            for (Map.Entry<KnobKind, Integer> e : values.entrySet()) {
                KnobSpec spec = spec(e.getKey());
                Integer val = e.getValue();
                if (val == null) {
                    problems.add(spec.label() + " must not be null");
                } else {
                    String err = spec.validate(val);
                    if (err != null) problems.add(err);
                }
            }
            return List.copyOf(problems);
        }

        /**
         * Builds an {@link AppController.Start} using command placeholders when present in
         * {@code commandPlaceholders}, and falling back to stack-appropriate environment variables.
         *
         * @param commandPlaceholders placeholders present in the app start command (e.g. {@code pool_size})
         * @param stack               detected stack/language (e.g. {@code "java"}, {@code "python"}, {@code "node"}, {@code "go"}, or null)
         */
        public AppController.Start toAppStart(List<String> commandPlaceholders, String stack) {
            List<String> phList = commandPlaceholders == null ? List.of() : commandPlaceholders;
            String normalizedStack = stack == null ? "java" : stack.strip().toLowerCase(Locale.ROOT);
            Map<String, String> placeholders = new LinkedHashMap<>();
            Map<String, String> env = new LinkedHashMap<>();

            for (Map.Entry<KnobKind, Integer> e : values.entrySet()) {
                KnobSpec spec = spec(e.getKey());
                int val = e.getValue();
                String err = spec.validate(val);
                if (err != null) throw new IllegalArgumentException(err);
                String strVal = Integer.toString(val);
                if (phList.contains(spec.placeholder())) {
                    placeholders.put(spec.placeholder(), strVal);
                } else {
                    for (String envVar : envVarsFor(e.getKey(), normalizedStack)) {
                        env.put(envVar, strVal);
                    }
                }
            }

            if (outboundFault.enabled()) {
                if (phList.contains(spec(KnobKind.OUTBOUND_LATENCY_SIM).placeholder())) {
                    placeholders.put(spec(KnobKind.OUTBOUND_LATENCY_SIM).placeholder(), Integer.toString(outboundFault.delayMs()));
                }
                env.putAll(outboundFault.toEnv());
            } else if (values.containsKey(KnobKind.OUTBOUND_LATENCY_SIM)) {
                int delay = values.get(KnobKind.OUTBOUND_LATENCY_SIM);
                if (delay > 0) {
                    env.put(ENV_OUTBOUND_DELAY_MS, Integer.toString(delay));
                }
            }

            return new AppController.Start(placeholders, env);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            Map<String, Integer> vals = new LinkedHashMap<>();
            for (Map.Entry<KnobKind, Integer> e : values.entrySet()) {
                vals.put(spec(e.getKey()).id(), e.getValue());
            }
            m.put("values", vals);
            m.put("outboundFault", outboundFault.toJson());
            return m;
        }
    }

    private static final List<KnobSpec> ALL_SPECS = List.of(
            new KnobSpec(
                    KnobKind.DB_POOL_SIZE,
                    "db_pool_size",
                    Settings.POOL,
                    "Maximum number of simultaneous database connections in the pool.",
                    "connections",
                    Settings.POOL_PLACEHOLDER,
                    List.of(Settings.HIKARI_ENV, "DB_POOL_MAX", "SQLALCHEMY_POOL_SIZE"),
                    10, 1, 100,
                    List.of(5, 10, 25, 50, 100)),
            new KnobSpec(
                    KnobKind.SERVER_THREAD_POOL,
                    "server_thread_pool",
                    "server thread pool size",
                    "Maximum HTTP worker threads or server workers handling concurrent requests.",
                    "threads",
                    "max_threads",
                    List.of("SERVER_TOMCAT_THREADS_MAX", "UVICORN_WORKERS", "UV_THREADPOOL_SIZE", "GOMAXPROCS"),
                    200, 1, 1000,
                    List.of(16, 50, 100, 200, 400)),
            new KnobSpec(
                    KnobKind.REQUEST_DB_TIMEOUT,
                    "request_db_timeout",
                    "request/DB timeout",
                    "Maximum time a request or database connection wait is allowed before failing fast.",
                    "ms",
                    "timeout_ms",
                    List.of("SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT", "SERVER_TOMCAT_CONNECTION_TIMEOUT", "DEVBUDDY_REQUEST_TIMEOUT_MS"),
                    5000, 100, 60_000,
                    List.of(500, 1000, 3000, 5000, 15000)),
            new KnobSpec(
                    KnobKind.OUTBOUND_LATENCY_SIM,
                    "outbound_latency_sim",
                    "slow outbound dependency",
                    "Injects artificial latency (and optional error rate) to simulate a slow downstream API.",
                    "ms",
                    "outbound_delay_ms",
                    List.of(ENV_OUTBOUND_DELAY_MS),
                    0, 0, 30_000,
                    List.of(0, 100, 250, 500, 1500, 3000))
    );

    public static List<KnobSpec> all() {
        return ALL_SPECS;
    }

    public static KnobSpec spec(KnobKind kind) {
        for (KnobSpec s : ALL_SPECS) {
            if (s.kind() == kind) return s;
        }
        throw new IllegalArgumentException("Unknown knob kind: " + kind);
    }

    /** Looks up a knob by enum name, id, label, or common alias ("pool", "threads", "timeout", "outbound"). */
    public static KnobSpec byId(String idOrName) {
        if (idOrName == null || idOrName.isBlank()) return null;
        String key = idOrName.strip().toLowerCase(Locale.ROOT);
        for (KnobSpec s : ALL_SPECS) {
            if (s.id().equals(key)
                    || s.kind().name().toLowerCase(Locale.ROOT).equals(key)
                    || s.label().toLowerCase(Locale.ROOT).equals(key)) {
                return s;
            }
        }
        return switch (key) {
            case "pool", "pool_size", "connections" -> spec(KnobKind.DB_POOL_SIZE);
            case "threads", "max_threads", "request thread count", "tomcat_threads", "workers" -> spec(KnobKind.SERVER_THREAD_POOL);
            case "timeout", "timeouts", "request timeouts", "timeout_ms", "db_timeout" -> spec(KnobKind.REQUEST_DB_TIMEOUT);
            case "outbound", "outbound_delay", "outbound_delay_ms", "slow_outbound" -> spec(KnobKind.OUTBOUND_LATENCY_SIM);
            default -> null;
        };
    }

    /** JSON-ready list of all preset experiment knobs for the Web UI. */
    public static List<Map<String, Object>> catalogJson() {
        return ALL_SPECS.stream().map(KnobSpec::toJson).toList();
    }

    private static List<String> envVarsFor(KnobKind kind, String stack) {
        return switch (kind) {
            case DB_POOL_SIZE -> switch (stack) {
                case "python" -> List.of("SQLALCHEMY_POOL_SIZE", "DB_POOL_MAX");
                case "node", "nodejs", "javascript", "typescript" -> List.of("PGPOOL_MAX", "DB_POOL_MAX");
                case "go", "golang" -> List.of("DB_MAX_OPEN_CONNS", "DB_POOL_MAX");
                default -> List.of(Settings.HIKARI_ENV);
            };
            case SERVER_THREAD_POOL -> switch (stack) {
                case "python" -> List.of("UVICORN_WORKERS", "WEB_CONCURRENCY");
                case "node", "nodejs", "javascript", "typescript" -> List.of("UV_THREADPOOL_SIZE");
                case "go", "golang" -> List.of("GOMAXPROCS");
                default -> List.of("SERVER_TOMCAT_THREADS_MAX");
            };
            case REQUEST_DB_TIMEOUT -> switch (stack) {
                case "python", "node", "nodejs", "javascript", "typescript", "go", "golang" ->
                        List.of("DEVBUDDY_REQUEST_TIMEOUT_MS");
                default -> List.of("SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT", "SERVER_TOMCAT_CONNECTION_TIMEOUT");
            };
            case OUTBOUND_LATENCY_SIM -> List.of(ENV_OUTBOUND_DELAY_MS);
        };
    }
}
