package com.proofix.agent.settings;

import com.proofix.agent.Thresholds;
import com.proofix.agent.app.AppController;
import com.proofix.runner.graph.store.GraphQueries;
import com.proofix.runner.graph.store.GraphStore;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The settings an experiment may change: a fixed allow-list owned by our code. Each has a neutral
 * name (the one the model and the person see), whether DevBuddy can measure its effect, and (when it
 * cannot) the reason. How a value reaches the app is a detail kept in here.
 *
 * <p>v1: {@value #POOL} (measurable), {@value #THREADS} and {@value #TIMEOUTS} (not measurable).
 * The pool size reaches the app through the {@code {pool_size}} placeholder of the --app-start
 * command when it has one (for every start: the current value for normal starts and the restore);
 * otherwise, when the map's pool is HikariCP, through the environment variable
 * {@value #HIKARI_ENV} for the experiment's start only (Spring's relaxed binding); otherwise not at
 * all. The current value is the map's pool size, else {@link Thresholds#POOL_SIZE_IF_UNKNOWN}
 * (and the result says it was assumed).
 */
public final class Settings {
    private Settings() {}

    public static final String POOL = "database connection pool size";
    public static final String THREADS = "request thread count";
    public static final String TIMEOUTS = "request timeouts";
    /** The placeholder of the --app-start command that takes the pool size. */
    public static final String POOL_PLACEHOLDER = "pool_size";
    static final String HIKARI_ENV = "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE";
    static final String HIKARI_KIND = "HikariCP";
    public static final String UNKNOWN_HOW = "DevBuddy does not know how to set the pool size for this app; add {"
            + POOL_PLACEHOLDER + "} to your --app-start command.";

    /**
     * One setting: its neutral name; whether DevBuddy can measure its effect (else {@code reason}); and the
     * words that name it in a proposed fix ({@code mentions}).
     */
    public record Setting(String name, boolean measurable, String reason, Pattern mentions, String noun) {}

    public static final List<Setting> ALL = List.of(
            new Setting(POOL, true, null, Pattern.compile("(?i)\\b(pool\\w*|connections?)\\b"), "pool"),
            new Setting(THREADS, false, "DevBuddy does not measure the server's request queue yet.",
                    Pattern.compile("(?i)\\bthreads?\\b"), "thread count"),
            new Setting(TIMEOUTS, false, "timeouts change errors, not speed; DevBuddy cannot compare them yet.",
                    Pattern.compile("(?i)\\btime-?outs?\\b"), "timeout"));

    /** The setting with this name (any case, spaces trimmed), or null. */
    public static Setting byName(String name) {
        if (name == null) return null;
        String n = name.strip().toLowerCase(Locale.ROOT);
        for (Setting s : ALL) if (s.name().equals(n)) return s;
        return null;
    }

    public static List<String> names() {
        return ALL.stream().map(Setting::name).toList();
    }

    /** How the pool size reaches this app. */
    public enum How { PLACEHOLDER, ENV, UNKNOWN }

    /** The pool size of this app: its current value (and whether it was assumed) and how DevBuddy sets it. */
    public record Pool(int current, boolean assumed, How how) {

        /** Why an experiment with {@code value} is not allowed, or null: 1..100 and at most 5 times the current value. */
        public String rangeProblem(int value) {
            int max = Math.min(Thresholds.POOL_SIZE_MAX, current * Thresholds.POOL_SIZE_MAX_FACTOR);
            if (value < Thresholds.POOL_SIZE_MIN || value > max) {
                return "the " + POOL + " must be " + Thresholds.POOL_SIZE_MIN + " to " + max + " (at most "
                        + Thresholds.POOL_SIZE_MAX_FACTOR + " times the current " + current + ", and at most "
                        + Thresholds.POOL_SIZE_MAX + ")";
            }
            if (value == current) return "the " + POOL + " is already " + current;
            return null;
        }

        /** A normal start (and the restore): the current value where the command takes one, else the app's own config. */
        public AppController.Start normal() {
            return how == How.PLACEHOLDER ? new AppController.Start(Map.of(POOL_PLACEHOLDER, Integer.toString(current)), Map.of())
                    : AppController.Start.PLAIN;
        }

        /**
         * A proof's copy in {@code dir}: started with its own config. The pool placeholder is left out of the
         * command and no pool variable is set, so the copy's own setting (or its default) is what runs.
         */
        public AppController.Start ownConfig(java.nio.file.Path dir) {
            return new AppController.Start(Map.of(), Map.of(), dir,
                    how == How.PLACEHOLDER ? java.util.Set.of(POOL_PLACEHOLDER) : java.util.Set.of());
        }

        /** The experiment's start with {@code value}. */
        public AppController.Start with(int value) {
            return switch (how) {
                case PLACEHOLDER -> new AppController.Start(Map.of(POOL_PLACEHOLDER, Integer.toString(value)), Map.of());
                case ENV -> new AppController.Start(Map.of(), Map.of(HIKARI_ENV, Integer.toString(value)));
                case UNKNOWN -> throw new IllegalStateException(UNKNOWN_HOW);
            };
        }
    }

    /** The pool of this app, from the map's pools and the --app-start command's placeholders. */
    public static Pool pool(List<Map<String, Object>> pools, List<String> placeholders) {
        Map<String, Object> p = pools.stream().sorted(Comparator.comparing(m -> String.valueOf(m.get("key")))).findFirst().orElse(null);
        Integer size = p != null && p.get("maxSize") instanceof Number n && n.intValue() > 0 ? n.intValue() : null;
        How how = placeholders.contains(POOL_PLACEHOLDER) ? How.PLACEHOLDER
                : p != null && HIKARI_KIND.equals(p.get("kind")) ? How.ENV : How.UNKNOWN;
        return new Pool(size == null ? Thresholds.POOL_SIZE_IF_UNKNOWN : size, size == null, how);
    }

    /** {@link #pool(List, List)} with the map's pools (an unreadable map: none). */
    public static Pool pool(Path graph, List<String> placeholders) {
        try {
            return pool(GraphQueries.pools(graph), placeholders);
        } catch (GraphStore.GraphStoreException e) {
            return pool(List.of(), placeholders);
        }
    }
}
