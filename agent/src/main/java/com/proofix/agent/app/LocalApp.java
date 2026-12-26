package com.proofix.agent.app;

import com.proofix.agent.setup.DevBuddyConfig;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Local mode: how DevBuddy builds and starts the person's app from devbuddy.yml, without changing any of their
 * files. The start is {@code java <DevBuddy's JVM flags> <javaArgs> -jar <jar> <DevBuddy's app args> <appArgs>},
 * or {@code start.command} with {@code {jvmFlags}} / {@code {appFlags}} where DevBuddy's flags go. Every flag DevBuddy
 * adds is listed in plain words for the report. Commands run without a shell; their text is never printed.
 */
public final class LocalApp {
    private LocalApp() {}

    /** {@code jvm} and {@code app}: added words; {@code listed}: what each does, for the report's safety section. */
    public record Flags(List<String> jvm, List<String> app, List<String> listed) {
        public static final Flags NONE = new Flags(List.of(), List.of(), List.of());
    }

    public static final String EXPOSE_METRICS = "--management.endpoints.web.exposure.include=health,metrics";
    /** Tomcat reports its thread metrics only with its MBean registry on. */
    public static final String TOMCAT_METRICS = "--server.tomcat.mbeanregistry.enabled=true";

    /**
     * DevBuddy's flags for one start. {@code jfrFile}: where the flight recording goes (null: none);
     * {@code otelAgent}: the tracing agent jar when downloaded (null: none) and its config file.
     */
    public static Flags flags(DevBuddyConfig c, Path jfrFile, Path otelAgent, Path otelConfig) {
        List<String> jvm = new ArrayList<>();
        List<String> app = new ArrayList<>();
        List<String> listed = new ArrayList<>();
        if (c.start().jfr() && jfrFile != null) {
            jvm.add("-XX:StartFlightRecording=filename=" + jfrFile.toAbsolutePath() + ",settings=profile,dumponexit=true");
            listed.add("Java Flight Recorder on (-XX:StartFlightRecording, profile settings), written to DevBuddy's data folder");
        }
        // never without DevBuddy's config: the agent's defaults would try to send traces to a collector
        if (c.start().tracing() && otelAgent != null && otelConfig != null && Files.isRegularFile(otelAgent)) {
            jvm.add("-javaagent:" + otelAgent.toAbsolutePath());
            jvm.add("-Dotel.config.file=" + otelConfig.toAbsolutePath());
            listed.add("OpenTelemetry Java agent (tracing to a local file, nothing sent out)");
        }
        if (c.start().exposeMetrics()) {
            app.add(EXPOSE_METRICS);
            app.add(TOMCAT_METRICS);
            listed.add("Actuator health and metrics endpoints exposed for this start (" + EXPOSE_METRICS + ", " + TOMCAT_METRICS + ")");
        }
        return new Flags(List.copyOf(jvm), List.copyOf(app), List.copyOf(listed));
    }

    /** The newest file matching {@code glob} (a * in the file name only), leaving out -plain, -sources and -javadoc jars. */
    public static Path findJar(Path appDir, String glob) throws IOException {
        String g = glob.replace('\\', '/');
        int slash = g.lastIndexOf('/');
        String folder = slash < 0 ? "." : g.substring(0, slash);
        String name = g.substring(slash + 1);
        if (folder.contains("*") || name.isEmpty()) throw new IOException("start.jar may use * in the file name only");
        Path dir = appDir.resolve(folder).normalize();
        PathMatcher m = FileSystems.getDefault().getPathMatcher("glob:" + name);
        if (!Files.isDirectory(dir)) throw new IOException("the jar folder does not exist (run the build first)");
        Path best = null;
        FileTime bestTime = null;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (!m.matches(p.getFileName()) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                if (n.endsWith("-plain.jar") || n.endsWith("-sources.jar") || n.endsWith("-javadoc.jar") || n.endsWith(".original")) continue;
                FileTime t = Files.getLastModifiedTime(p);
                if (best == null || t.compareTo(bestTime) > 0) {
                    best = p;
                    bestTime = t;
                }
            }
        }
        if (best == null) throw new IOException("no jar matches start.jar (run the build first, or fix start.jar)");
        return best.toAbsolutePath();
    }

    /** The start words with DevBuddy's flags in place. */
    public static List<String> words(DevBuddyConfig c, Path appDir, Flags f) throws CommandWords.CommandException, IOException {
        List<String> out = new ArrayList<>();
        if (c.start().command() != null) {
            for (String w : CommandWords.split(c.start().command())) {
                if (w.equals("{jvmFlags}")) out.addAll(f.jvm());
                else if (w.equals("{appFlags}")) out.addAll(f.app());
                else out.add(w);
            }
            return out;
        }
        out.add(javaCommand());
        out.addAll(f.jvm());
        if (!c.start().javaArgs().isBlank()) out.addAll(CommandWords.split(c.start().javaArgs()));
        out.add("-jar");
        out.add(findJar(appDir, c.start().jar()).toString());
        out.addAll(f.app());
        if (!c.start().appArgs().isBlank()) out.addAll(CommandWords.split(c.start().appArgs()));
        return out;
    }

    /** The java of the JDK running DevBuddy (Java 21+), so the app gets a known runtime. */
    static String javaCommand() {
        Path home = Path.of(System.getProperty("java.home"));
        Path exe = home.resolve("bin").resolve(System.getProperty("os.name", "").toLowerCase().startsWith("windows") ? "java.exe" : "java");
        return Files.isRegularFile(exe) ? exe.toString() : "java";
    }

    /** How the build went: {@code ok}, else why (safe to print: no command text, no output). */
    public record Built(boolean ok, String why, Duration took) {}

    /** Runs {@code start.build} once in the app's folder; its output goes to {@code log}. No build set: ok. */
    public static Built build(DevBuddyConfig c, Path appDir, Path log, Map<String, String> env, Duration timeout) {
        return c.start().build() == null ? new Built(true, null, Duration.ZERO) : build(c.start().build(), appDir, log, env, timeout);
    }

    /** The same for one given command. */
    public static Built build(String command, Path appDir, Path log, Map<String, String> env, Duration timeout) {
        long t0 = System.nanoTime();
        try {
            List<String> words = new ArrayList<>(CommandWords.split(command));
            words = CommandWords.resolveIn(windowsScript(words, appDir), appDir); // npm is npm.cmd on Windows
            Files.createDirectories(log.toAbsolutePath().getParent());
            ProcessBuilder b = new ProcessBuilder(words).directory(appDir.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            b.environment().clear();
            b.environment().putAll(env);
            Process p = b.start();
            FullSpeed.keep(p);
            p.getOutputStream().close();
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                RealAppLauncher.of(p).stop(Duration.ofSeconds(5));
                return new Built(false, "the build did not finish within " + timeout.toMinutes() + " minutes", took(t0));
            }
            return p.exitValue() == 0 ? new Built(true, null, took(t0))
                    : new Built(false, "the build failed (exit code " + p.exitValue() + "); its output is in the log", took(t0));
        } catch (CommandWords.CommandException e) {
            return new Built(false, "start.build: " + e.getMessage().replace("--app-start", "the command"), took(t0));
        } catch (IOException e) {
            return new Built(false, "the build could not be run (" + e.getClass().getSimpleName() + ")", took(t0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Built(false, "the build was interrupted", took(t0));
        }
    }

    /** A wrapper script in the app's folder (mvnw.cmd, gradlew.bat, ./mvnw) is run from there. */
    static List<String> windowsScript(List<String> words, Path appDir) {
        String first = words.get(0);
        Path local = appDir.resolve(first).normalize();
        if (!first.contains("/") && !first.contains("\\") && !Files.isRegularFile(local)) return words;
        if (Files.isRegularFile(local)) {
            List<String> out = new ArrayList<>(words);
            out.set(0, local.toAbsolutePath().toString());
            return out;
        }
        return words;
    }

    private static Duration took(long t0) {
        return Duration.ofNanos(System.nanoTime() - t0);
    }
}
