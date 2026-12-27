package com.proofix.agent.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The container of an app that DevBuddy started with Docker ("docker run", "docker compose up", or a script that runs one).
 * Ending that command leaves the container running, so its address stays taken. It is the one container that publishes the
 * app's port: DevBuddy starts an app only when nothing answers there, so what publishes the port while the command runs is
 * the app's. {@code program}: the Docker (or Podman) command to stop it with.
 */
public record DockerApp(String id, String program) {

    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    /** "127.0.0.1:5077->80/tcp", "[::]:8000-8010->8000-8010/tcp": the ports on this computer. */
    private static final Pattern PUBLISHED = Pattern.compile(":(\\d{1,5})(?:-(\\d{1,5}))?->");
    private static final int ANSWER_SECONDS = 10;
    /** What Docker gives the app to end by itself. */
    private static final int STOP_SECONDS = 5;

    /** The app's container, or null: not started with Docker, or it can't be told which one. {@code words}: the start command; {@code app}: its process. */
    public static DockerApp of(List<String> words, ProcessHandle app, int port, Map<String, String> env) {
        String program = program(words, app);
        if (program == null || !app.isAlive()) return null;
        String id = publishes(run(List.of(program, "ps", "--no-trunc", "--format", "{{.ID}}\t{{.Ports}}"), env, ANSWER_SECONDS), port);
        return id == null ? null : new DockerApp(id, program);
    }

    /** Stops this container, and no other one of the same project. */
    public void stop(Map<String, String> env) {
        if (ID.matcher(id).matches()) run(List.of(program, "stop", "-t", String.valueOf(STOP_SECONDS), id), env, STOP_SECONDS + ANSWER_SECONDS);
    }

    private static String program(List<String> words, ProcessHandle app) {
        List<String> all = new ArrayList<>();
        if (!words.isEmpty()) all.add(words.get(0));
        try (Stream<ProcessHandle> started = app.descendants()) {
            started.map(p -> p.info().command().orElse("")).forEach(all::add);
        }
        for (String word : all) {
            String name = program(word);
            if (name != null) return word.toLowerCase(Locale.ROOT).contains("compose") ? name : word;
        }
        return null;
    }

    /** "docker" or "podman" for the path of such a program, else null. */
    static String program(String word) {
        try {
            Path file = Path.of(word.replace('\\', '/')).getFileName();
            Matcher m = Pattern.compile("(docker|podman)(?:-compose)?(?:\\.(?:exe|cmd|bat))?").matcher(file == null ? "" : file.toString().toLowerCase(Locale.ROOT));
            return m.matches() ? m.group(1) : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /** The id of the one container that publishes {@code port} on this computer; null when none or several do. */
    static String publishes(String ps, int port) {
        String found = null;
        for (String line : ps.split("\\R")) {
            String[] w = line.split("\t", 2);
            if (w.length < 2 || !ID.matcher(w[0]).matches()) continue;
            boolean has = PUBLISHED.matcher(w[1]).results().anyMatch(m -> {
                int from = Integer.parseInt(m.group(1));
                return port >= from && port <= (m.group(2) == null ? from : Integer.parseInt(m.group(2)));
            });
            if (!has) continue;
            if (found != null) return null;
            found = w[0];
        }
        return found;
    }

    /** What the command printed; "" when it can't be run or takes too long. */
    private static String run(List<String> words, Map<String, String> env, int seconds) {
        try {
            ProcessBuilder b = new ProcessBuilder(words).redirectError(ProcessBuilder.Redirect.DISCARD);
            b.environment().clear();
            b.environment().putAll(env);
            Process p = b.start();
            p.getOutputStream().close();
            CompletableFuture<String> said = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                try {
                    said.complete(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException e) {
                    said.complete("");
                }
            });
            if (p.waitFor(seconds, TimeUnit.SECONDS)) return said.get(1, TimeUnit.SECONDS);
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        } catch (IOException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "";
    }
}
