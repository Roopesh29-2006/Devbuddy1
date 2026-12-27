package com.proofix.agent.ui;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The DevBuddy page's server ({@code chat --ui}): the JDK's own HTTP server, bound to 127.0.0.1 only.
 * <ul>
 *   <li>Every request: the Host header must be {@code 127.0.0.1:<port>} or {@code localhost:<port>} (no DNS
 *       rebinding), and an Origin, when present, must be {@code http://} one of those. Otherwise 403. No CORS
 *       headers are ever sent.</li>
 *   <li>The page's own files (a fixed list shipped in the jar, code only, no data) need nothing more: a browser
 *       cannot add a header when it opens a link.</li>
 *   <li>Every data and command endpoint needs the chat's token in the {@value #TOKEN_HEADER} header (never a
 *       cookie, never the URL). The token is 32 random bytes per chat; the opened link carries it in the
 *       fragment, which browsers never send to a server. It is never written to the saved chat or a log.</li>
 *   <li>Every answer: a strict Content-Security-Policy (only this server; no inline code, no outside host),
 *       nosniff, no referrer, no caching. Anything not on the list: 404, no listing.</li>
 * </ul>
 */
public final class UiServer implements AutoCloseable {

    public static final String TOKEN_HEADER = "X-DevBuddy-Token";
    public static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; "
            + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
    static final int MAX_BODY = 64 * 1024;

    /** The page's files: published path -> resource and content type. Nothing else is ever served. */
    static final Map<String, String[]> FILES = files();

    private static Map<String, String[]> files() {
        Map<String, String[]> m = new LinkedHashMap<>();
        m.put("/", new String[] {"index.html", "text/html; charset=utf-8"});
        for (String css : new String[] {"app.css"}) m.put("/" + css, new String[] {css, "text/css; charset=utf-8"});
        for (String js : new String[] {"events.js", "chat.js", "flow.js", "charts.js", "cards.js", "telemetry.js", "repo.js", "proofcard.js", "questions.js"}) {
            m.put("/" + js, new String[] {js, "text/javascript; charset=utf-8"});
        }
        return Map.copyOf(m);
    }

    /** A data or command endpoint: called only after the Host, Origin and token checks passed. */
    public interface Handler {
        void handle(HttpExchange x) throws IOException;
    }

    private final HttpServer server;
    private final ExecutorService threads;
    private final String token;
    private final int port;
    private final Map<String, Handler> endpoints = new ConcurrentHashMap<>();

    private UiServer(HttpServer server, ExecutorService threads, String token) {
        this.server = server;
        this.threads = threads;
        this.token = token;
        this.port = server.getAddress().getPort();
    }

    /** Starts on 127.0.0.1:{@code port} (0: a free port). */
    public static UiServer start(int port) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 16);
        ExecutorService threads = Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "devbuddy-page");
            t.setDaemon(true);
            return t;
        });
        s.setExecutor(threads);
        UiServer ui = new UiServer(s, threads, newToken());
        s.createContext("/", ui::dispatch);
        s.start();
        return ui;
    }

    static String newToken() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public int port() {
        return port;
    }

    /** The link opened once (the token in the fragment). Print it only to the terminal. */
    public URI link() {
        return URI.create("http://127.0.0.1:" + port + "/#" + token);
    }

    /** Tests compare against it; nothing else reads it. */
    String token() {
        return token;
    }

    /** Adds a data or command endpoint at {@code path} (exact match). */
    public void endpoint(String path, Handler h) {
        if (FILES.containsKey(path)) throw new IllegalArgumentException("a page file has that path");
        endpoints.put(path, h);
    }

    private void dispatch(HttpExchange x) throws IOException {
        try {
            Headers h = x.getResponseHeaders();
            h.set("Content-Security-Policy", CSP);
            h.set("X-Content-Type-Options", "nosniff");
            h.set("Referrer-Policy", "no-referrer");
            h.set("Cache-Control", "no-store");
            h.set("X-Frame-Options", "DENY");
            if (!hostOk(x.getRequestHeaders().getFirst("Host")) || !originOk(x.getRequestHeaders().getFirst("Origin"))) {
                send(x, 403, "text/plain; charset=utf-8", "forbidden");
                return;
            }
            String path = x.getRequestURI().getRawPath();
            if (path.equals("/favicon.ico")) { // the browser asks on its own; the page has no icon
                x.sendResponseHeaders(204, -1);
                return;
            }
            String[] file = FILES.get(path);
            if (file != null) {
                if (!x.getRequestMethod().equals("GET") && !x.getRequestMethod().equals("HEAD")) {
                    send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                byte[] body = resource(file[0]);
                if (body == null) {
                    send(x, 404, "text/plain; charset=utf-8", "not found");
                    return;
                }
                sendBytes(x, 200, file[1], body);
                return;
            }
            Handler e = endpoints.get(path);
            if (e == null) {
                send(x, 404, "text/plain; charset=utf-8", "not found");
                return;
            }
            if (!tokenOk(x.getRequestHeaders().getFirst(TOKEN_HEADER))) {
                send(x, 403, "text/plain; charset=utf-8", "forbidden");
                return;
            }
            e.handle(x);
        } catch (IOException | RuntimeException e) {
            try {
                send(x, 500, "text/plain; charset=utf-8", "error");
            } catch (IOException | RuntimeException ignored) {
                // the browser went away
            }
        } finally {
            x.close();
        }
    }

    boolean hostOk(String host) {
        if (host == null) return false;
        String hp = host.strip().toLowerCase(Locale.ROOT);
        return hp.equals("127.0.0.1:" + port) || hp.equals("localhost:" + port);
    }

    boolean originOk(String origin) {
        if (origin == null) return true;
        String o = origin.strip().toLowerCase(Locale.ROOT);
        return o.equals("http://127.0.0.1:" + port) || o.equals("http://localhost:" + port);
    }

    boolean tokenOk(String given) {
        if (given == null) return false;
        return MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = UiServer.class.getResourceAsStream("/ui/" + name)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    /** Reads a request body of at most {@value #MAX_BODY} bytes (null when larger). */
    public static byte[] body(HttpExchange x) throws IOException {
        byte[] b = x.getRequestBody().readNBytes(MAX_BODY + 1);
        return b.length > MAX_BODY ? null : b;
    }

    public static void send(HttpExchange x, int status, String type, String text) throws IOException {
        sendBytes(x, status, type, text.getBytes(StandardCharsets.UTF_8));
    }

    public static void json(HttpExchange x, int status, Object value) throws IOException {
        byte[] b = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(value);
        sendBytes(x, status, "application/json; charset=utf-8", b);
    }

    static void sendBytes(HttpExchange x, int status, String type, byte[] body) throws IOException {
        x.getResponseHeaders().set("Content-Type", type);
        boolean head = x.getRequestMethod().equals("HEAD");
        x.sendResponseHeaders(status, head ? -1 : body.length == 0 ? -1 : body.length);
        if (!head && body.length > 0) {
            try (OutputStream o = x.getResponseBody()) {
                o.write(body);
            }
        }
    }

    @Override
    public void close() {
        stop(0);
    }

    /** Stops, giving open exchanges (an event stream sending its last event) up to {@code seconds} to finish. */
    public void stop(int seconds) {
        server.stop(seconds);
        threads.shutdownNow();
    }
}
