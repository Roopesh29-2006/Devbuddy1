package com.proofix.agent.ui;

import com.proofix.agent.polyglot.PolyglotRepoService;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An address with a secret in it is refused before the page shows it, and the refusal does not repeat it. */
class CloneAddressTest {

    static final String CANARY = "canary-token-000000";

    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(strings = {"https://user:" + CANARY + "@example.com/repo.git", "https://" + CANARY + "@example.com/repo.git",
            "ssh://git:" + CANARY + "@example.com/repo.git"})
    void anAddressWithASecretIsRefusedAndNeverShown(String url) {
        List<String> shown = new ArrayList<>();
        Events events = new Events();
        events.watch((type, ev) -> shown.add(ev.toString()));
        try (TelemetryCollector tc = new TelemetryCollector(0);
             UiWorkbench wb = new UiWorkbench(events, tc, new PolyglotRepoService(dir.resolve("ws")))) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> wb.cloneAndAnalyze(url));
            assertFalse(e.getMessage().contains(CANARY), e.getMessage());
        }
        assertTrue(shown.stream().noneMatch(s -> s.contains(CANARY)), shown.toString());
    }
}
