package com.proofix.runner.angio;

import java.nio.file.Path;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * Where the angiogram keeps its files: the DevBuddy data folder, the same per-user cache
 * location as the Relate native ({@code %LOCALAPPDATA%\DevBuddy} on Windows,
 * {@code ~/Library/Caches/DevBuddy} on macOS, {@code $XDG_CACHE_HOME/DevBuddy} or
 * {@code ~/.cache/DevBuddy} elsewhere). {@code -Ddevbuddy.data.dir} replaces it (tests use this).
 * Nothing is ever written into a scanned repository.
 */
public final class AngioPaths {

    public static final String DATA_PROPERTY = "devbuddy.data.dir";

    private final Path root;

    public AngioPaths(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** From the system property, else the per-user cache location. */
    public static AngioPaths fromSystem() throws AngioException {
        return new AngioPaths(root(System::getenv, System.getProperty(DATA_PROPERTY), System.getProperty("user.home"),
                System.getProperty("os.name")));
    }

    static Path root(UnaryOperator<String> env, String property, String userHome, String osName) throws AngioException {
        if (property != null && !property.isEmpty()) return Path.of(property);
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        Path base;
        if (os.startsWith("windows")) {
            String local = env.apply("LOCALAPPDATA");
            if (local == null || local.isEmpty()) throw new AngioException("LOCALAPPDATA is not set");
            base = Path.of(local);
        } else if (os.startsWith("mac") || os.startsWith("darwin")) {
            base = home(userHome).resolve("Library").resolve("Caches");
        } else {
            String xdg = env.apply("XDG_CACHE_HOME");
            base = xdg != null && !xdg.isEmpty() && Path.of(xdg).isAbsolute() ? Path.of(xdg) : home(userHome).resolve(".cache");
        }
        return base.resolve("DevBuddy");
    }

    private static Path home(String userHome) throws AngioException {
        if (userHome == null || userHome.isEmpty() || userHome.equals("?")) {
            throw new AngioException("user home is not set; set -D" + DATA_PROPERTY);
        }
        return Path.of(userHome);
    }

    public Path root() {
        return root;
    }

    /** The agent configuration and the trace file the running app writes to. */
    public Path live() {
        return root.resolve("angio").resolve("live");
    }

    public Path liveTraces() {
        return live().resolve("traces.jsonl");
    }

    public Path agentConfig() {
        return live().resolve("otel.yaml");
    }

    /** One folder per measure run. */
    public Path runs() {
        return root.resolve("angio").resolve("runs");
    }

    /** One folder per step-up test, holding one folder per level. */
    public Path stepups() {
        return root.resolve("angio").resolve("stepups");
    }

    /** One token file per remote host (see {@link RemoteHostCheck}). */
    public Path hosts() {
        return root.resolve("hosts");
    }

    /** Where fetch-agent.ps1 puts the pinned agent jar. */
    public Path agentJar() {
        return root.resolve("otel").resolve(OtelAgent.VERSION).resolve("opentelemetry-javaagent.jar");
    }
}
