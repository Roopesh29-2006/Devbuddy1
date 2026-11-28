package com.proofix.agent.ui;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * What the chat's tools print (progress lines, restarts, the proof's steps) goes to the page as
 * {@code line} events, one per finished line, instead of the terminal. A line starting with {@value #LOUD}
 * (the app could not be restarted) also goes to the terminal.
 */
public final class UiLines extends PrintStream {

    public static final String LOUD = "!!!";

    public UiLines(UiEvents events, PrintStream terminal) {
        super(new Sink(events, terminal), true, StandardCharsets.UTF_8);
    }

    private static final class Sink extends OutputStream {
        private final UiEvents events;
        private final PrintStream terminal;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();

        Sink(UiEvents events, PrintStream terminal) {
            this.events = events;
            this.terminal = terminal;
        }

        @Override
        public synchronized void write(int b) {
            if (b == '\n') {
                String text = line.toString(StandardCharsets.UTF_8).replace("\r", "");
                line.reset();
                if (text.isBlank()) return;
                events.emit("line", Map.of("text", text));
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
