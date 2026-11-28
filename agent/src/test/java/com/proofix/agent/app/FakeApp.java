package com.proofix.agent.app;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntPredicate;

/**
 * Stands in for the person's app (no real app, no child process): each start opens a small loopback
 * HTTP server on {@link #port} and records the words and environment it was started with. Starts can
 * be told to exit at once, to never print the ready text, or to fail to stop.
 */
public final class FakeApp implements AppProcess.Launcher {

    /** One start: its words (placeholders filled), environment and folder (null: the current one). */
    public record Start(List<String> words, Map<String, String> env, Path dir) {
        public Set<String> envNames() {
            return new TreeSet<>(env.keySet());
        }
    }

    public final int port;
    public final List<Start> starts = new ArrayList<>();
    public int stops;
    /** The line a started app prints when it is ready. */
    public String readyLine = "demo data: ready";
    /** Start number (1-based) -> exits at once. */
    public IntPredicate exitsAtStart = n -> false;
    /** Start number -> never prints the ready line. */
    public IntPredicate neverPrintsReady = n -> false;
    /** Start number -> cannot be stopped. */
    public IntPredicate stopFails = n -> false;
    /** Start number -> what every request answers (200), for example JSON for the answer check. */
    public java.util.function.IntFunction<String> answer = n -> "ok";
    /**
     * Start number -> the app answers HTTP before it is ready, like an app that seeds its data after its
     * server is up: its first {@link #SEEDING_ANSWERS} requests get 404 with an empty body, and its ready line
     * is printed only after them.
     */
    public IntPredicate seedsLate = n -> false;
    public static final int SEEDING_ANSWERS = 2;
    /** Start number -> the app answers this status instead of 200 (with an empty body for 4xx and 5xx). */
    public java.util.function.IntUnaryOperator status = n -> 200;

    /** Start number -> the launch itself throws. */
    public IntPredicate launchFails = n -> false;
    private Running current;

    public FakeApp() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    public boolean running() {
        return current != null && current.isAlive();
    }

    /** The latest start (or null). */
    public AppProcess current() {
        return current;
    }

    public Start last() {
        return starts.get(starts.size() - 1);
    }

    @Override
    public AppProcess start(List<String> words, Map<String, String> env, Path log, Path dir) throws IOException {
        int n = starts.size() + 1;
        if (launchFails.test(n)) throw new IOException("cannot run");
        starts.add(new Start(List.copyOf(words), Map.copyOf(env), dir));
        Files.createDirectories(log.toAbsolutePath().getParent());
        Files.writeString(log, "starting with " + words.size() + " words\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        Running r = new Running(n);
        if (!exitsAtStart.test(n)) {
            r.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
            java.util.concurrent.atomic.AtomicInteger seen = new java.util.concurrent.atomic.AtomicInteger();
            r.server.createContext("/", x -> {
                x.getRequestBody().readAllBytes();
                int k = seen.incrementAndGet();
                if (seedsLate.test(n) && k <= SEEDING_ANSWERS) { // still seeding: nothing there yet
                    if (k == SEEDING_ANSWERS && !neverPrintsReady.test(n)) {
                        Files.writeString(log, readyLine + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
                    }
                    x.sendResponseHeaders(404, -1);
                    x.close();
                    return;
                }
                int st = status.applyAsInt(n);
                byte[] b = st >= 400 ? new byte[0] : answer.apply(n).getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(st, b.length == 0 ? -1 : b.length);
                if (b.length > 0) x.getResponseBody().write(b);
                x.close();
            });
            r.server.start();
            if (!neverPrintsReady.test(n) && !seedsLate.test(n)) {
                Files.writeString(log, readyLine + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            }
        }
        current = r;
        return r;
    }

    private final class Running implements AppProcess {
        final int n;
        HttpServer server;
        boolean alive;

        Running(int n) {
            this.n = n;
            this.alive = !exitsAtStart.test(n);
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public boolean stop(Duration grace) {
            stops++;
            if (stopFails.test(n)) return false;
            if (server != null) server.stop(0);
            alive = false;
            return true;
        }
    }

    /** A host with this fake app, the given environment, and recorded shutdown hooks. */
    public AppHost host(Map<String, String> environment, List<Thread> hooks) {
        return new AppHost(this, () -> environment, hooks::add, hooks::remove);
    }
}
