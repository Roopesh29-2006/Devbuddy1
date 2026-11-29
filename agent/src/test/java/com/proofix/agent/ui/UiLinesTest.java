package com.proofix.agent.ui;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tools' lines in the page: plain outside a run; inside one, grouped, a running level in place, a summary line. */
class UiLinesTest {

    final Events events = new Events();
    final ByteArrayOutputStream terminal = new ByteArrayOutputStream();
    final UiLines lines = new UiLines(events, new PrintStream(terminal, true, StandardCharsets.UTF_8));

    /** Each line and steps event as one short string. */
    List<String> seen() {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> e : events.after(0)) {
            if (e.get("type").equals("line")) {
                out.add("line " + e.getOrDefault("group", "-") + " " + e.getOrDefault("key", "-") + (Boolean.TRUE.equals(e.get("live")) ? " live" : "")
                        + " | " + e.get("text"));
            } else {
                out.add("steps " + e.get("group") + (Boolean.TRUE.equals(e.get("done")) ? " done" : "") + " | " + e.get("summary"));
            }
        }
        return out;
    }

    @Test
    void aRunsLinesAreGroupedTheLevelUpdatesInPlaceAndTheSummaryCountsWhatIsDone() {
        lines.println("Restarted your app from your folder; it is ready.");
        lines.openRun("Load test of POST /a");
        lines.live("stepup-warmup", "Warming up POST /a with 10 users for 10 seconds (not counted)...");
        lines.done("stepup-warmup", "Warming up POST /a with 10 users for 10 seconds (not counted)...", null);
        lines.live("stepup-10", "Testing 10 users...");
        lines.live("stepup-10", "Testing 10 users... 12 of 20 s");
        lines.done("stepup-10", "Testing 10 users... done: avg 13 ms, 0 errors", 10);
        lines.live("stepup-50", "Testing 50 users...");
        lines.println("Stopping: the 10-minute testing budget would run out.");
        lines.done("stepup-50", "Testing 50 users... done: avg 21 ms, 0 errors", 50);
        lines.endRun();
        lines.openRun("Proof of fix/x on POST /a");
        lines.endRun();
        lines.println("after the runs");
        assertEquals(List.of(
                "line - - | Restarted your app from your folder; it is ready.",
                "line g1 stepup-warmup live | Warming up POST /a with 10 users for 10 seconds (not counted)...",
                "line g1 stepup-warmup | Warming up POST /a with 10 users for 10 seconds (not counted)...",
                "steps g1 | Load test of POST /a: starting",
                "line g1 stepup-10 live | Testing 10 users...",
                "line g1 stepup-10 live | Testing 10 users... 12 of 20 s",
                "line g1 stepup-10 | Testing 10 users... done: avg 13 ms, 0 errors",
                "steps g1 | Load test of POST /a: 1 level done (10 users)",
                "line g1 stepup-50 live | Testing 50 users...",
                "line g1 - | Stopping: the 10-minute testing budget would run out.",
                "steps g1 | Load test of POST /a: 1 step, 1 level done (10 users)",
                "line g1 stepup-50 | Testing 50 users... done: avg 21 ms, 0 errors",
                "steps g1 | Load test of POST /a: 1 step, 2 levels done (10, 50 users)",
                "steps g1 done | Load test of POST /a: 1 step, 2 levels done (10, 50 users)",
                "steps g2 done | Proof of fix/x on POST /a: starting",
                "line - - | after the runs"), seen());
    }

    @Test
    void aLoudLineInARunStillGoesToTheTerminal() {
        lines.openRun("Experiment on POST /a");
        lines.println("!!! DevBuddy could not restart your app.");
        lines.endRun();
        assertEquals("!!! DevBuddy could not restart your app.\n", terminal.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
        assertEquals("steps g1 done | Experiment on POST /a: 1 step", seen().get(seen().size() - 1));
    }

    @Test
    void theSummaryLine() {
        assertEquals("L: starting", UiLines.summary("L", 0, List.of()));
        assertEquals("L: 1 level done (1 user)", UiLines.summary("L", 0, List.of(1)));
        assertEquals("L: 2 levels done (1, 5 users)", UiLines.summary("L", 0, List.of(1, 5)));
        assertEquals("L: 3 steps, 4 levels done (25, 50, 25, 50 users)", UiLines.summary("L", 3, List.of(25, 50, 25, 50)));
    }
}
