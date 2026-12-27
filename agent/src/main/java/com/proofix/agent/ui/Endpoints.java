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
        register(server, events, input, approver, branches, null, null);
    }

    public static void register(UiServer server, Events events, UiInput input, UiApprover approver,
                                java.util.function.Supplier<List<String>> branches,
                                TelemetryCollector telemetry, UiWorkbench workbench) {
        server.endpoint("/branches", x -> {
            if (!x.getRequestMethod().equals("GET")) {
                UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                return;
            }
            List<String> b;
            try {
                b = workbench == null ? null : workbench.branches();
                if (b == null) b = branches.get();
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
            } else if (workbench != null && workbench.provesHere()) {
                Map<String, Object> res = workbench.startProof(b);
                UiServer.json(x, Boolean.TRUE.equals(res.get("accepted")) ? 202 : 409, res);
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
            if (workbench != null && text != null && !input.ended() && workbench.shouldHandleChatQuestion(text)) {
                Map<String, Object> res = workbench.handleChatQuestion(text.strip(), b);
                boolean accepted = Boolean.TRUE.equals(res.get("accepted"));
                UiServer.json(x, accepted ? 202 : 409, res);
                return;
            }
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
            if (workbench != null) workbench.forgetLogin();
            input.end();
            UiServer.json(x, 202, Map.of("accepted", true));
        });
        if (telemetry != null) {
            server.endpoint("/telemetry", x -> {
                if (!x.getRequestMethod().equals("GET")) {
                    UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                streamTelemetry(x, telemetry, events);
            });
            server.endpoint("/telemetry/snapshot", x -> {
                if (!x.getRequestMethod().equals("GET")) {
                    UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                UiServer.json(x, 200, Map.of("latest", telemetry.latest(), "history", telemetry.history()));
            });
        }
        if (workbench != null) {
            server.endpoint("/repo/state", x -> {
                if (!x.getRequestMethod().equals("GET")) {
                    UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                UiServer.json(x, 200, workbench.state());
            });
            server.endpoint("/repo/clone", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                String source = b.path("source").isTextual() ? b.path("source").asText() : null;
                try {
                    UiServer.json(x, 200, workbench.cloneAndAnalyze(source));
                } catch (IllegalArgumentException e) {
                    UiServer.json(x, 400, Map.of("ok", false, "why", e.getMessage()));
                } catch (IOException | RuntimeException e) {
                    UiServer.json(x, 500, Map.of("ok", false, "why", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
            });
            server.endpoint("/repo/start", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                boolean attachOnly = b.path("attachOnly").asBoolean(false);
                String command = b.path("command").isTextual() ? b.path("command").asText() : null;
                String baseUrl = b.path("baseUrl").isTextual() ? b.path("baseUrl").asText() : null;
                String healthPath = b.path("healthPath").isTextual() ? b.path("healthPath").asText() : null;
                try {
                    UiServer.json(x, 200, workbench.startOrAttach(attachOnly, command, baseUrl, healthPath,
                            b.path("testCommand").asText(""), b.path("countRows").asBoolean(false)));
                } catch (IllegalArgumentException e) {
                    UiServer.json(x, 400, Map.of("ok", false, "why", e.getMessage()));
                } catch (RuntimeException e) {
                    UiServer.json(x, 500, Map.of("ok", false, "why", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
            });
            server.endpoint("/repo/stop", x -> {
                if (post(x) == null) return;
                UiServer.json(x, 200, workbench.stopApp());
            });
            server.endpoint("/repo/check", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                Map<String, Object> res = workbench.startQuickCheck(b);
                boolean accepted = Boolean.TRUE.equals(res.get("accepted"));
                UiServer.json(x, accepted ? 202 : 409, res);
            });
            server.endpoint("/repo/settings", x -> {
                if (!x.getRequestMethod().equals("GET")) {
                    UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                UiServer.json(x, 200, workbench.settings());
            });
            server.endpoint("/repo/setting", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                Map<String, Object> res = workbench.startSettingTest(b);
                UiServer.json(x, Boolean.TRUE.equals(res.get("accepted")) ? 202 : 409, res);
            });
            server.endpoint("/repo/login", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                Map<String, Object> res = workbench.startLogin(b);
                UiServer.json(x, Boolean.TRUE.equals(res.get("accepted")) ? 202 : 409, res);
            });
            server.endpoint("/repo/questions", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                Map<String, Object> res = workbench.startQuestions(b);
                UiServer.json(x, Boolean.TRUE.equals(res.get("accepted")) ? 202 : 409, res);
            });
            server.endpoint("/repo/check-all", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                Map<String, Object> res = workbench.startCheckAll(b, null);
                boolean accepted = Boolean.TRUE.equals(res.get("accepted"));
                UiServer.json(x, accepted ? 202 : 409, res);
            });
            server.endpoint("/proof/card", x -> {
                JsonNode b = post(x);
                if (b == null) return;
                Map<String, Object> res = workbench.generateProofCard();
                boolean ok = Boolean.TRUE.equals(res.get("ok"));
                UiServer.json(x, ok ? 200 : 400, res);
            });
            server.endpoint("/proof/card/svg", x -> {
                if (!x.getRequestMethod().equals("GET")) {
                    UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                var svg = workbench.latestCardSvg();
                if (svg.isEmpty()) {
                    UiServer.send(x, 404, "text/plain; charset=utf-8", "no proof card generated yet");
                    return;
                }
                x.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"devbuddy-proof-card.svg\"");
                UiServer.send(x, 200, "image/svg+xml; charset=utf-8", svg.get());
            });
            server.endpoint("/knobs", x -> {
                if (!x.getRequestMethod().equals("GET")) {
                    UiServer.send(x, 405, "text/plain; charset=utf-8", "method not allowed");
                    return;
                }
                UiServer.json(x, 200, Map.of("knobs", workbench.knobsCatalog()));
            });
        }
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

    /** Streams 1-second live telemetry + calculations over SSE until the client disconnects or session ends. */
    static void streamTelemetry(HttpExchange x, TelemetryCollector telemetry, Events events) throws IOException {
        x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        x.sendResponseHeaders(200, 0);
        OutputStream o = x.getResponseBody();
        java.util.concurrent.BlockingQueue<Map<String, Object>> queue = new java.util.concurrent.LinkedBlockingQueue<>(16);
        java.util.function.Consumer<Map<String, Object>> sub = snap -> {
            if (!queue.offer(snap)) {
                queue.poll();
                queue.offer(snap);
            }
        };
        telemetry.subscribe(sub);
        try {
            // Send initial rolling history immediately
            String init = "event: history\ndata: " + JSON.writeValueAsString(Map.of("history", telemetry.history())) + "\n\n";
            o.write(init.getBytes(StandardCharsets.UTF_8));
            o.flush();
            while (events == null || !events.ended()) {
                Map<String, Object> snap = queue.poll(5, java.util.concurrent.TimeUnit.SECONDS);
                if (snap == null) {
                    o.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    String s = "event: tick\ndata: " + JSON.writeValueAsString(snap) + "\n\n";
                    o.write(s.getBytes(StandardCharsets.UTF_8));
                }
                o.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            telemetry.unsubscribe(sub);
            o.close();
        }
    }
}
