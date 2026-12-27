package com.proofix.agent.polyglot;

import com.proofix.agent.app.AppEnv;
import com.proofix.agent.app.DockerApp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Which programs belong to an app DevBuddy started. A note on disk ({@code running/app-<id>.txt}: process ids with their
 * start times) lets the next DevBuddy stop an app that outlived the one that started it; and the owner of a port is
 * checked, so that an answer from another program is never taken for the app's.
 */
public final class OwnApps {
    private OwnApps() {}

    private static final String HEAD = "devbuddy ";
    private static final String APP = "app ";
    private static final String CONTAINER = "container ";

    private static String line(String what, ProcessHandle p) {
        return p.info().startInstant().map(t -> what + p.pid() + " " + t.toEpochMilli()).orElse(null);
    }

    /** Notes the app's programs as they are now. */
    static void note(Path dir, String id, ProcessHandle app) {
        note(dir, id, app, null);
    }

    /** {@code container}: the app's, when it was started with Docker, else null. */
    static void note(Path dir, String id, ProcessHandle app, DockerApp container) {
        List<String> lines = new ArrayList<>();
        String me = line(HEAD, ProcessHandle.current());
        if (me == null) return;
        lines.add(me);
        Stream.concat(Stream.of(app), app.descendants()).map(p -> line(APP, p)).filter(java.util.Objects::nonNull).forEach(lines::add);
        if (container != null) lines.add(CONTAINER + container.id() + " " + container.program());
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve("app-" + id + ".txt"), lines);
        } catch (IOException e) {
            // without the note a leftover has to be stopped by hand
        }
    }

    static void forget(Path dir, String id) {
        try {
            Files.deleteIfExists(dir.resolve("app-" + id + ".txt"));
        } catch (IOException e) {
            // its programs are gone, so the note does nothing
        }
    }

    /** Stops apps whose DevBuddy is gone. Only programs with the noted id and start time, and what they started. */
    static int stopLeftovers(Path dir) {
        if (!Files.isDirectory(dir)) return 0;
        int apps = 0;
        try (DirectoryStream<Path> notes = Files.newDirectoryStream(dir, "app-*.txt")) {
            for (Path note : notes) {
                List<String> lines = Files.readAllLines(note);
                if (lines.isEmpty() || find(lines.get(0), HEAD).isPresent()) continue; // its DevBuddy still looks after it
                Set<ProcessHandle> all = new LinkedHashSet<>();
                for (String l : lines) find(l, APP).ifPresent(p -> {
                    all.add(p);
                    p.descendants().forEach(all::add);
                });
                List<DockerApp> containers = lines.stream().filter(l -> l.startsWith(CONTAINER)).map(l -> l.substring(CONTAINER.length()).split(" ", 2))
                        .filter(w -> w.length == 2).map(w -> new DockerApp(w[0], w[1])).toList();
                if (!all.isEmpty() || !containers.isEmpty()) apps++;
                containers.forEach(c -> c.stop(AppEnv.forApp(System.getenv(), java.util.Map.of())));
                stop(all);
                if (all.stream().noneMatch(ProcessHandle::isAlive)) Files.deleteIfExists(note);
            }
        } catch (IOException | RuntimeException e) {
            // the port check then says that the address is taken
        }
        return apps;
    }

    static void stop(Set<ProcessHandle> all) {
        all.forEach(ProcessHandle::destroy);
        for (ProcessHandle p : all) {
            try {
                p.onExit().get(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                p.destroyForcibly();
            }
        }
    }

    private static Optional<ProcessHandle> find(String line, String what) {
        String[] w = line.startsWith(what) ? line.substring(what.length()).split(" ") : new String[0];
        if (w.length != 2 || !w[0].matches("\\d{1,18}") || !w[1].matches("\\d{1,18}")) return Optional.empty();
        return ProcessHandle.of(Long.parseLong(w[0])).filter(ProcessHandle::isAlive)
                .filter(p -> p.info().startInstant().map(t -> t.toEpochMilli() == Long.parseLong(w[1])).orElse(false));
    }

    /** "java.exe (process 123)" when a program other than {@code app} answers at {@code port}; null: the app's own, or it can't be told. */
    static String stranger(int port, ProcessHandle app) {
        Instant began = app.info().startInstant().orElse(null);
        String program = app.info().command().map(c -> Path.of(c).getFileName().toString().toLowerCase(java.util.Locale.ROOT)).orElse("");
        if (began == null || port <= 0 || program.matches("(?:docker|podman|wsl)(?:-compose)?(?:\\.exe)?")) return null; // these answer through a program of their own
        String found = null;
        for (long pid : listeners(port)) {
            ProcessHandle owner = ProcessHandle.of(pid).orElse(null);
            if (owner == null) return null;
            boolean older = false;
            for (ProcessHandle p = owner; p != null; p = p.parent().orElse(null)) {
                if (p.pid() == app.pid()) return null;
                older |= p.info().startInstant().map(t -> t.isBefore(began)).orElse(false);
            }
            if (!older) return null; // perhaps the app's: a program between them may have ended
            found = owner.info().command().map(c -> Path.of(c).getFileName().toString()).orElse("a program") + " (process " + pid + ")";
        }
        return found;
    }

    /** The program files of the app that answer at {@code port}; all of the app's when the port's owner can't be told. */
    static List<Path> programs(int port, ProcessHandle app) {
        List<ProcessHandle> all = Stream.concat(Stream.of(app), app.descendants()).toList();
        List<Long> owners = listeners(port);
        List<ProcessHandle> answer = all.stream().filter(p -> owners.contains(p.pid())).toList();
        List<Path> out = new ArrayList<>();
        for (ProcessHandle p : answer.isEmpty() ? all : answer) p.info().command().map(Path::of).ifPresent(out::add);
        return out;
    }

    private static List<Long> listeners(int port) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
        List<Long> out = new ArrayList<>();
        try {
            Process p = new ProcessBuilder(windows ? List.of("netstat", "-ano") : List.of("lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN", "-t"))
                    .redirectErrorStream(true).start();
            p.getOutputStream().close();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.ISO_8859_1))) {
                for (String l = r.readLine(); l != null; l = r.readLine()) {
                    long pid = windows ? listener(l, port) : l.strip().matches("\\d{1,18}") ? Long.parseLong(l.strip()) : -1;
                    if (pid > 0 && !out.contains(pid)) out.add(pid);
                }
            }
            p.waitFor(5, TimeUnit.SECONDS);
        } catch (IOException e) {
            return List.of(); // no such tool: it can't be told
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    /** The process id of one netstat line that listens on {@code port}, else -1. The state's word is in the person's language: the far side ":0" tells. */
    static long listener(String line, int port) {
        String[] w = line.strip().split("\\s+");
        if (w.length < 5 || !w[0].equalsIgnoreCase("TCP") || !w[1].endsWith(":" + port) || !w[2].endsWith(":0")) return -1;
        return w[w.length - 1].matches("\\d{1,18}") ? Long.parseLong(w[w.length - 1]) : -1;
    }

    /** The programs that answer at {@code port}; none when it can't be told. */
    public static List<ProcessHandle> answering(int port) {
        return listeners(port).stream().map(ProcessHandle::of).flatMap(Optional::stream).toList();
    }
}
