package com.proofix.agent.ui;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The DevBuddy page of one chat: its server, its events, what the person types there and the approver that
 * asks there. {@link #close} ends the stream with an {@code ended} event and stops the server.
 */
public final class Page implements AutoCloseable {

    /** How long the server waits for open streams to send the {@code ended} event when it stops. */
    static final int STOP_SECONDS = 2;

    private final UiServer server;
    private final Events events = new Events();
    private final Busy busy = new Busy(events);
    private final UiInput input = new UiInput(busy);
    private final UiApprover approver;
    private final TelemetryCollector telemetry = new TelemetryCollector();
    private final UiWorkbench workbench;
    private boolean closed;

    /** The local branch names for "Test a fix" (none until the chat says how to read them). */
    private volatile java.util.function.Supplier<List<String>> branches = List::of;

    private Page(UiServer server, PrintStream terminal, Clock clock) {
        this.server = server;
        this.approver = new UiApprover(events, terminal, clock);
        this.telemetry.attachEvents(events);
        this.workbench = new UiWorkbench(events, telemetry);
        this.workbench.approver(approver);
        Endpoints.register(server, events, input, approver, () -> branches.get(), telemetry, workbench);
    }

    /** Where {@code /branches} reads the local branch names from. */
    public void branches(java.util.function.Supplier<List<String>> source) {
        this.branches = source == null ? List::of : source;
    }

    public static Page start(int port, PrintStream terminal, Clock clock) throws IOException {
        return new Page(UiServer.start(port), terminal, clock);
    }

    public UiServer server() {
        return server;
    }

    public Events events() {
        return events;
    }

    public UiInput input() {
        return input;
    }

    public UiApprover approver() {
        return approver;
    }

    public TelemetryCollector telemetry() {
        return telemetry;
    }

    public UiWorkbench workbench() {
        return workbench;
    }

    /**
     * Replays a resumed chat's earlier entries as events (what was asked and answered, the notices and the
     * reports exactly as shown then), so the page starts where the chat is.
     */
    public void replay(List<Map<String, Object>> entries) {
        for (Map<String, Object> e : entries) {
            String type = String.valueOf(e.get("type"));
            switch (type) {
                case "user", "notice" -> events.emit(type, Map.of("text", String.valueOf(e.get("text")), "earlier", true));
                case "agent" -> events.emit("agent", Map.of("text", String.valueOf(e.get("text")), "earlier", true));
                case "approval" -> events.emit("notice", Map.of("text", e.get("question") + " " + e.get("answer"), "earlier", true));
                case "report", "fallback" -> {
                    if (e.get("rendered") instanceof String text) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("rendered", text);
                        r.put("earlier", true);
                        if ("fallback".equals(type)) r.put("fallback", true);
                        events.emit("report", r);
                    }
                }
                default -> { }
            }
        }
    }

    /** Ends the chat in the page: a waiting question is answered no, the {@code ended} event goes out, the server stops. */
    @Override
    public synchronized void close() {
        close(null);
    }

    public synchronized void close(String line) {
        if (closed) return;
        closed = true;
        approver.close();
        input.end();
        telemetry.close();
        workbench.close();
        Map<String, Object> f = new LinkedHashMap<>();
        if (line != null) f.put("text", line);
        events.end(f);
        server.stop(STOP_SECONDS);
    }
}
