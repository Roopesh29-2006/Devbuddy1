package com.proofix.agent.ui;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An app that prints several lines per request must not push the results off the page. */
class NoisyAppTest {

    @Test
    void anAppThatPrintsALotShowsOnlyItsFirstLinesAndThenOnePerSecond() throws Exception {
        Events events = new Events();
        try (TelemetryCollector tc = new TelemetryCollector(0); UiWorkbench wb = new UiWorkbench(events, tc)) {
            var lines = wb.appLines();
            for (int i = 0; i < 20_000; i++) lines.accept("line " + i);
            int shown = events.of("repo_progress").size();
            assertTrue(shown >= UiWorkbench.APP_LINES && shown < UiWorkbench.APP_LINES + 60, "shown: " + shown);
        }
    }

    @Test
    void statusLinesNeverTakeTheLastPlaces() {
        Events events = new Events();
        for (int i = 0; i < Events.MAX_EVENTS + 10; i++) events.emit("repo_progress", Map.of("text", "x"));
        events.emit("quick_check_done", Map.of("page", "GET /a"));
        assertEquals(1, events.of("quick_check_done").size());
        assertEquals(Events.MAX_STATUS_LINES, events.of("repo_progress").size());
    }
}
