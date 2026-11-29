package com.proofix.agent.ui;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the chat's tools print (progress lines, restarts, the proof's steps) goes to the page as
 * {@code line} events, one per finished line, instead of the terminal. A line starting with {@value #LOUD}
 * (the app could not be restarted) also goes to the terminal.
 * <p>
 * Grouped progress: while a test, experiment or proof runs ({@link #openRun} to {@link #endRun}), every line carries
 * the run's {@code group}. A running level is one {@code line} with a {@code key} and {@code live: true} that the
 * page updates in place ({@link #live}); when it is done, a line with the same key replaces it ({@link #done}).
 * After each finished line a {@code steps {group, summary, done}} event gives the run's summary line (what the
 * page collapses the finished lines under), computed here: for example "Load test of GET /a: 2 levels done
 * (10, 50 users)".
 */
public final class UiLines extends PrintStream {

    public static final String LOUD = "!!!";

    private final Sink sink;

    public UiLines(UiEvents events, PrintStream terminal) {
        this(new Sink(events, terminal));
    }

    private UiLines(Sink sink) {
        super(sink, true, StandardCharsets.UTF_8);
        this.sink = sink;
    }

    /** A run starts (a test, an experiment, a proof): {@code label} names it, as in "Load test of GET /a". */
    public void openRun(String label) {
        flush();
        sink.open(label);
    }

    /** The run is over: its summary goes out once more, done. */
    public void endRun() {
        flush();
        sink.closeGroup();
    }

    /** A line that is still changing (a running level), shown in place of the earlier one with the same {@code key}. */
    public void live(String key, String text) {
        flush();
        sink.keyed(key, text, true, null);
    }

    /**
     * The finished line for {@code key}; {@code levelUsers}: the users of the level it finishes (counted in the
     * summary), or null (a warm-up: shown, not counted).
     */
    public void done(String key, String text, Integer levelUsers) {
        flush();
        sink.keyed(key, text, false, levelUsers);
    }

    /** "2 levels done (10, 50 users)", "5 steps, 1 level done (25 users)", "starting". */
    static String summary(String label, int steps, List<Integer> levels) {
        List<String> parts = new ArrayList<>();
        if (steps > 0) parts.add(steps + (steps == 1 ? " step" : " steps"));
        if (!levels.isEmpty()) {
            StringBuilder s = new StringBuilder().append(levels.size()).append(levels.size() == 1 ? " level" : " levels").append(" done (");
            for (int i = 0; i < levels.size(); i++) s.append(i == 0 ? "" : ", ").append(levels.get(i));
            int last = levels.get(levels.size() - 1);
            parts.add(s.append(last == 1 && levels.size() == 1 ? " user)" : " users)").toString());
        }
        return label + ": " + (parts.isEmpty() ? "starting" : String.join(", ", parts));
    }

    private static final class Sink extends OutputStream {
        private final UiEvents events;
        private final PrintStream terminal;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private int groups;
        private String group;
        private String label;
        private int steps;
        private final List<Integer> levels = new ArrayList<>();

        Sink(UiEvents events, PrintStream terminal) {
            this.events = events;
            this.terminal = terminal;
        }

        synchronized void open(String l) {
            if (group != null) closeGroup();
            group = "g" + (++groups);
            label = l;
            steps = 0;
            levels.clear();
        }

        synchronized void closeGroup() {
            if (group == null) return;
            steps(true);
            group = null;
        }

        synchronized void keyed(String key, String text, boolean live, Integer levelUsers) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("text", text);
            if (group != null) e.put("group", group);
            e.put("key", key);
            e.put("live", live);
            events.emit("line", e);
            if (!live && group != null) {
                if (levelUsers != null) levels.add(levelUsers);
                steps(false);
            }
        }

        private void steps(boolean done) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("group", group);
            e.put("summary", summary(label, steps, levels));
            e.put("done", done);
            events.emit("steps", e);
        }

        @Override
        public synchronized void write(int b) {
            if (b == '\n') {
                String text = line.toString(StandardCharsets.UTF_8).replace("\r", "");
                line.reset();
                if (text.isBlank()) return;
                if (group == null) {
                    events.emit("line", Map.of("text", text));
                } else {
                    events.emit("line", Map.of("text", text, "group", group));
                    steps++;
                    steps(false);
                }
                if (text.startsWith(LOUD)) {
                    terminal.println(text);
                    terminal.flush();
                }
            } else if (line.size() < 8192) {
                line.write(b);
            }
        }
    }
}
