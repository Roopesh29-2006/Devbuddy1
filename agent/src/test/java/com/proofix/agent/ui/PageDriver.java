package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * Drives a {@code chat --ui} in a test the way the page does: the chat runs on its own thread, the opened
 * link gives the port and token, {@code /events} is read as a stream, and commands are posted with the token.
 * Waiting here is a test's bounded wait for the chat thread, never part of DevBuddy.
 */
public final class PageDriver implements AutoCloseable {

    static final Duration WAIT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CompletableFuture<URI> link = new CompletableFuture<>();
    private final CompletableFuture<Integer> exit = new CompletableFuture<>();
    private final LinkedBlockingQueue<Map<String, Object>> stream = new LinkedBlockingQueue<>();
    public final List<Map<String, Object>> seen = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private Thread chat;

    /** What the chat's environment gets as its browser: records the link. */
    public Consumer<URI> browser() {
        return link::complete;
    }

    /** Starts the chat ({@code run} returns its exit code) and the event stream. */
    public PageDriver start(IntSupplier run) throws Exception {
        chat = new Thread(() -> {
            try {
                exit.complete(run.getAsInt());
            } catch (Throwable t) {
                exit.completeExceptionally(t);
            }
        }, "test-chat");
        chat.setDaemon(true);
        chat.start();
        link.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        Thread reader = new Thread(() -> read(0, stream), "test-events");
        reader.setDaemon(true);
        reader.start();
        return this;
    }

    public URI link() throws Exception {
        return link.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }

    String base() throws Exception {
        URI l = link();
        return "http://127.0.0.1:" + l.getPort();
    }

    String token() throws Exception {
        return link().getFragment();
    }

    /** Reads {@code /events?after=} into {@code into} until the chat ends. */
    void read(long after, LinkedBlockingQueue<Map<String, Object>> into) {
        read(after, into, () -> { });
    }

    /** The same; {@code connected} runs once the stream is open. */
    void read(long after, LinkedBlockingQueue<Map<String, Object>> into, Runnable connected) {
        try {
            HttpRequest r = HttpRequest.newBuilder(URI.create(base() + "/events?after=" + after))
                    .header(UiServer.TOKEN_HEADER, token()).GET().build();
            HttpResponse<java.io.InputStream> a = http.send(r, HttpResponse.BodyHandlers.ofInputStream());
            connected.run();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(a.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> e = JSON.readValue(line.substring(6), Map.class);
                        into.add(e);
                    }
                }
            }
        } catch (Exception e) {
            // the stream ends with the chat
        }
    }

    /** Every event from the start, read again from a new stream (as a reloaded page does), until the chat ends. */
    public List<Map<String, Object>> replay(long after) throws Exception {
        return replay(after, () -> { });
    }

    public List<Map<String, Object>> replay(long after, Runnable connected) throws Exception {
        LinkedBlockingQueue<Map<String, Object>> q = new LinkedBlockingQueue<>();
        read(after, q, connected);
        return new ArrayList<>(q);
    }

    /** The next event of {@code type} (skipping and keeping the others in {@link #seen}). */
    public Map<String, Object> next(String type) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < end) {
            Map<String, Object> e = stream.poll(1, TimeUnit.SECONDS);
            if (e == null) continue;
            seen.add(e);
            if (type.equals(e.get("type"))) return e;
        }
        throw new AssertionError("no " + type + " event; seen: " + types());
    }

    /** Waits until DevBuddy is idle again (its busy event with busy false), as the page does before sending more. */
    public void idle() throws Exception {
        while (!Boolean.FALSE.equals(next("busy").get("busy"))) {
            // a status line while it works
        }
    }

    /** Reads the rest of the stream (until the chat ended). */
    public void drain() throws Exception {
        next("ended");
    }

    public List<String> types() {
        return seen.stream().map(e -> String.valueOf(e.get("type"))).toList();
    }

    public HttpResponse<String> post(String path, Object body) throws Exception {
        return post(path, body, token());
    }

    public HttpResponse<String> post(String path, Object body, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json");
        if (token != null) b.header(UiServer.TOKEN_HEADER, token);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    public HttpResponse<String> ask(String text) throws Exception {
        return post("/ask", Map.of("text", text));
    }

    public HttpResponse<String> approve(Object id, boolean yes) throws Exception {
        return post("/approve", Map.of("id", id, "yes", yes));
    }

    public HttpResponse<String> exitChat() throws Exception {
        return post("/exit", Map.of());
    }

    public int exitCode() throws Exception {
        return exit.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
        if (!exit.isDone()) {
            try {
                exitChat();
            } catch (Exception ignored) {
                // already gone
            }
        }
    }
}
