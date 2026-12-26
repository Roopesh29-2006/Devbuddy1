package com.proofix.agent.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Starts the app as a child process of DevBuddy: as the person's user, in the current folder (or the given one), with
 * exactly the environment given ({@link AppEnv}), stdout and stderr appended to the log file, stdin
 * closed. Stopping ends the whole process tree, innermost first, so a start script (for example one
 * that runs the app and a database container) gets to clean up when its app exits.
 */
public final class RealAppLauncher implements AppProcess.Launcher {

    @Override
    public AppProcess start(List<String> words, Map<String, String> env, Path log, Path dir) throws IOException {
        Files.createDirectories(log.toAbsolutePath().getParent());
        ProcessBuilder b = new ProcessBuilder(words);
        if (dir != null) b.directory(dir.toFile());
        b.environment().clear();
        b.environment().putAll(env);
        b.redirectErrorStream(true);
        b.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        Process p = b.start();
        FullSpeed.keep(p);
        p.getOutputStream().close();
        return new Child(p);
    }

    /** A started process as an {@link AppProcess}: stopping it ends its whole process tree. */
    public static AppProcess of(Process p) {
        return new Child(p);
    }

    static final class Child implements AppProcess {
        private final Process process;

        Child(Process process) {
            this.process = process;
        }

        @Override
        public boolean isAlive() {
            return process.isAlive();
        }

        @Override
        public long pid() {
            return process.pid();
        }

        @Override
        public boolean stop(Duration grace) {
            ProcessHandle root = process.toHandle();
            List<ProcessHandle> all = root.descendants().toList();
            // the innermost first: the server itself; its start command then sees it exit and cleans up
            for (ProcessHandle h : all) if (h.children().findAny().isEmpty() && !consoleHost(h)) h.destroy();
            if (!waitFor(root, grace)) {
                for (ProcessHandle h : root.descendants().toList()) h.destroyForcibly();
                root.destroyForcibly();
                waitFor(root, Duration.ofSeconds(10));
            }
            for (ProcessHandle h : all) if (h.isAlive()) h.destroyForcibly(); // nothing it started is left behind
            return !root.isAlive() && all.stream().noneMatch(ProcessHandle::isAlive);
        }

        /** Windows' console host of a console program: not the app; ending it first would kill the app abruptly. */
        static boolean consoleHost(ProcessHandle h) {
            return h.info().command().map(c -> c.toLowerCase(java.util.Locale.ROOT).endsWith("conhost.exe")).orElse(false);
        }

        private static boolean waitFor(ProcessHandle h, Duration d) {
            try {
                h.onExit().get(d.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException | ExecutionException e) {
                return !h.isAlive();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !h.isAlive();
            }
        }
    }
}
