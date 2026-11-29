package com.proofix.agent.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The page's data and command endpoints (the token is checked by {@link UiServer} first):
 * <ul>
 *   <li>{@code GET /events?after=<seq>}: Server-Sent Events, every event after that sequence number (0 or
 *       none: all of them, so a reload or reconnect loses nothing), then new ones as they come;</li>
 *   <li>{@code POST /ask {text}}, {@code POST /approve {id, yes}}, {@code POST /exit}; while DevBuddy is busy
 *       ({@link Busy}) {@code /ask} and {@code /prove} answer 409 with a plain reason, {@code /approve} and
 *       {@code /exit} always work;</li>
 *   <li>{@code POST /prove {ref, page?}}: a proof of a branch or commit, run by the chat through prove_fix's own
 *       approval (only a plain branch or commit name is taken);</li>
 *   <li>{@code GET /branches}: the local branch names (one preset git command, the proof's safety).</li>
 * </ul>
 */
public final class Endpoints {
    private Endpoints() {}

    static final long KEEP_ALIVE_MS = 15_000;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void register(UiServer server, Events events, UiInput input, UiApprover approver,
                                java.util.function.Supplier<List<String>> branches) {
        server.endpoint("/branches", x -> {
            if (!x.getRequestMethod().equals("GET")) {
                UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                return;
            }
            List<String> b;
            try {
                b = branches.get();
            } catch (RuntimeException e) {
                b = List.of();
            }
            UiServer.json(x, 200, Map.of("branches", b));
        });
        server.endpoint("/prove", x -> {
            JsonNode b = post(x);
            if (b == null) return;
            String ref = b.path("ref").isTextual() ? b.path("ref").asText().strip() : null;
            String page = b.path("page").isTextual() ? b.path("page").asText() : null;
            if (input.ended()) {
                UiServer.json(x, 409, Map.of("accepted", false, "why", "the chat has ended"));
            } else if (!com.proofix.agent.proof.Git.safeRef(ref)) {
                UiServer.json(x, 400, Map.of("accepted", false, "why", "give a branch or commit name, like fix/my-change"));
            } else if (page != null && page.length() > 200) {
                UiServer.json(x, 400, Map.of("accepted", false, "why", "the page is too long"));
            } else {
                taken(x, input.prove(ref, page), "give a branch or commit name, like fix/my-change");
            }
        });
        server.endpoint("/events", x -> {
            if (!x.getRequestMethod().equals("GET")) {
                UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                return;
            }
            stream(x, events, after(x.getRequestURI().getRawQuery()));
        });
        server.endpoint("/ask", x -> {
            JsonNode b = post(x);
            if (b == null) return;
            String text = b.path("text").isTextual() ? b.path("text").asText() : null;
            taken(x, input.ask(text), "a question needs 1 to " + UiInput.MAX_QUESTION + " characters");
        });
        server.endpoint("/approve", x -> {
            JsonNode b = post(x);
            if (b == null) return;
            if (!b.path("id").isTextual() || !b.path("yes").isBoolean()) {
                UiServer.json(x, 400, Map.of("accepted", false, "why", "needs id and yes"));
                return;
            }
            boolean counted = approver.answer(b.path("id").asText(), b.path("yes").asBoolean());
            UiServer.json(x, 200, Map.of("accepted", counted));
        });
        server.endpoint("/exit", x -> {
            if (post(x) == null) return;
            approver.close();
            input.end();
            UiServer.json(x, 202, Map.of("accepted", true));
        });
    }

    /** 202 when taken; 409 when the chat has ended or DevBuddy is busy (a plain reason); 400 with {@code invalid}. */
    private static void taken(HttpExchange x, UiInput.Taken t, String invalid) throws IOException {
        switch (t) {
            case ACCEPTED -> UiServer.json(x, 202, Map.of("accepted", true));
            case ENDED -> UiServer.json(x, 409, Map.of("accepted", false, "why", "the chat has ended"));
            case BUSY -> UiServer.json(x, 409, Map.of("accepted", false, "why", UiInput.BUSY_WHY));
            case INVALID -> UiServer.json(x, 400, Map.of("accepted", false, "why", invalid));
        }
    }

    /** The JSON object of a POST (an empty body is {}), or null after answering 405 or 400. */
    static JsonNode post(HttpExchange x) throws IOException {
        if (!x.getRequestMethod().equals("POST")) {
            UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
            return null;
        }
        byte[] body = UiServer.body(x);
        if (body == null) {
            UiServer.json(x, 413, Map.of("accepted", false, "why", "too large"));
            return null;
        }
        if (body.length == 0) return JSON.createObjectNode();
        try {
            JsonNode n = JSON.readTree(body);
            if (n != null && n.isObject()) return n;
        } catch (IOException e) {
            // answered below
        }
        UiServer.json(x, 400, Map.of("accepted", false, "why", "the body must be a JSON object"));
        return null;
    }

    static long after(String query) {
        if (query == null) return 0;
        for (String p : query.split("&")) {
            if (p.startsWith("after=") && p.substring(6).matches("\\d{1,12}")) return Long.parseLong(p.substring(6));
        }
        return 0;
    }

    /** Writes events after {@code seq} as they come, with a keep-alive comment when quiet, until the chat ends. */
    static void stream(HttpExchange x, Events events, long seq) throws IOException {
        x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        x.sendResponseHeaders(200, 0);
        OutputStream o = x.getResponseBody();
        long last = seq;
        try {
            while (true) {
                List<Map<String, Object>> batch = events.await(last, KEEP_ALIVE_MS);
                if (batch.isEmpty()) {
                    if (events.ended()) break;
                    o.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    for (Map<String, Object> e : batch) {
                        last = ((Number) e.get("seq")).longValue();
                        String s = "id: " + last + "\nevent: " + e.get("type") + "\ndata: " + JSON.writeValueAsString(e) + "\n\n";
                        o.write(s.getBytes(StandardCharsets.UTF_8));
                    }
                }
                o.flush();
                if (events.ended() && events.after(last).isEmpty()) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            o.close();
        }
    }
}
