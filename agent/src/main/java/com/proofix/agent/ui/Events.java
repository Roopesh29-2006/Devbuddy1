package com.proofix.agent.ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The chat's events for the page, in order, kept in memory for the whole chat so a page that connects late
 * or reconnects gets everything again ({@link #after}). Each event has a sequence number ({@code seq},
 * from 1), a {@code type} and its fields. Never written to disk. After {@link #end} nothing more comes.
 */
public final class Events implements UiEvents {

    /** At most this many events are kept; a chat never comes near it. */
    static final int MAX_EVENTS = 50_000;
    /** Status lines stop here, so that they never take the place of a result. */
    static final int MAX_STATUS_LINES = MAX_EVENTS / 2;

    /** Events that hold measured times. */
    private static final java.util.Set<String> RESULTS = java.util.Set.of("quick_check_done", "sweep_done", "login_done", "proof", "setting_test", "report", "questions_done");

    private final List<Map<String, Object>> log = new ArrayList<>();
    private boolean ended;
    private final List<java.util.function.BiConsumer<String, Map<String, Object>>> watchers = new ArrayList<>();

    /** {@code w} sees every event (but {@code busy}) as it is logged, under this log's lock. */
    synchronized void watch(java.util.function.BiConsumer<String, Map<String, Object>> w) {
        watchers.add(w);
    }

    @Override
    public synchronized void emit(String type, Map<String, Object> fields) {
        if (ended || log.size() >= ("repo_progress".equals(type) ? MAX_STATUS_LINES : MAX_EVENTS)) return;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("seq", (long) log.size() + 1);
        e.put("type", type);
        if (fields != null) for (Map.Entry<String, Object> f : fields.entrySet()) if (!f.getKey().equals("seq")) e.put(f.getKey(), f.getValue());
        if (RESULTS.contains(type) && !e.containsKey("error")) e.put(com.proofix.agent.app.FullSpeed.FIELD, com.proofix.agent.app.FullSpeed.status());
        Map<String, Object> logged = java.util.Collections.unmodifiableMap(e);
        log.add(logged);
        notifyAll();
        if (!"busy".equals(type)) for (var w : watchers) w.accept(type, logged);
    }

    /** The last event: {@code ended}, with {@code fields}. */
    public synchronized void end(Map<String, Object> fields) {
        emit("ended", fields);
        ended = true;
        notifyAll();
    }

    public synchronized boolean ended() {
        return ended;
    }

    /** The events after sequence number {@code seq} (0: all). */
    public synchronized List<Map<String, Object>> after(long seq) {
        int from = (int) Math.max(0, Math.min(seq, log.size()));
        return List.copyOf(log.subList(from, log.size()));
    }

    /** {@link #after}, waiting up to {@code millis} for one when there is none yet (and the chat has not ended). */
    public synchronized List<Map<String, Object>> await(long seq, long millis) throws InterruptedException {
        if (seq >= log.size() && !ended) wait(millis);
        return after(seq);
    }

    /** Every event so far of {@code type} (tests). */
    public synchronized List<Map<String, Object>> of(String type) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : log) if (type.equals(e.get("type"))) out.add(e);
        return out;
    }
}
