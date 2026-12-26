package com.proofix.agent.ui;

import com.proofix.agent.findings.Finding;
import com.proofix.agent.polyglot.InsideLook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a coding agent gets from "devbuddy sustain". */
class SustainCommandTest {

    private static String refused(Path dir, String... args) {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(2, SustainCommand.run(args, dir, new PrintStream(new ByteArrayOutputStream()), new PrintStream(err)));
        return err.toString();
    }

    @Test
    void whatItCannotTestSafelyIsRefusedBeforeAnythingStarts(@TempDir Path dir) throws Exception {
        assertTrue(refused(dir, "sustain", "--users", "10").contains("--page and --users are needed"));
        assertTrue(refused(dir, "sustain", "--page", "POST /orders", "--users", "10").contains("only GET pages"));
        assertTrue(refused(dir, "sustain", "--page", "/orders", "--users", "many").contains("whole number"));
        assertTrue(refused(dir, "sustain", "--page", "/orders", "--users", "0").contains("whole number"));
        assertTrue(refused(dir, "sustain", "--page").contains("incomplete"));
        assertTrue(refused(dir, "sustain", "--page", "/orders", "--users", "10").contains("devbuddy.yml"));
        Files.writeString(dir.resolve("devbuddy.yml"), "target: {mode: attach, port: 8080}\nready: {healthUrl: /}\n");
        assertTrue(refused(dir, "sustain", "--page", "/orders", "--users", "10").contains("target.mode local"));
    }

    private static final Finding LIMIT = new Finding("blind", Finding.LIMIT, "DevBuddy can't see some calls", List.of(), Map.of());
    private static final Finding CAUSE = new Finding("n-plus-one", Finding.POSSIBLE_CAUSE, "About 13 database calls per record", List.of(), Map.of());

    @Test
    void theEvidenceSaysWhatWasMeasuredAndNeverThatTheCauseIsProven() {
        Sustain.Step good = new Sustain.Step(500, 500, 20, 0, null, false, 0.4);
        Sustain.Step bad = new Sustain.Step(1000, 300, 5000, 0.25, "no answer in time", false, 0.99);
        Sustain.Result r = new Sustain.Result(Sustain.Answer.CANNOT, "CAN'T SUSTAIN 10,000 users", "why", List.of(good, bad), 500, 10, 600);
        Sustain flow = new Sustain(null, 1000);
        Map<String, Object> p = SustainCommand.packet(new SustainCheck.Outcome(r, flow, new InsideLook.Seen("", List.of(LIMIT, CAUSE)), "", ""), "GET /orders", 10_000, 1000,
                Instant.parse("2026-12-26T10:00:00.123Z"));
        assertEquals("sustain-20261226T100000", p.get("runId"));
        assertEquals(Map.of("method", "GET", "path", "/orders"), p.get("endpoint"));
        Map<?, ?> said = (Map<?, ?>) p.get("sustain");
        assertEquals("CANNOT", said.get("answer"));
        assertEquals(5000L, said.get("sustainedUsers"));
        assertEquals(List.of(true, false), ((List<?>) p.get("levels")).stream().map(l -> ((Map<?, ?>) l).get("wentWell")).toList());
        assertEquals(Map.of("rule", "n-plus-one", "text", CAUSE.text(), "confirmedByExperiment", false), p.get("suspectedCause"));

        Map<String, Object> none = SustainCommand.packet(new SustainCheck.Outcome(r, flow, new InsideLook.Seen("", List.of(LIMIT)), "", ""), "GET /orders", 10_000, 1000, Instant.now());
        assertFalse(none.containsKey("suspectedCause"), "not seeing something is no cause");
    }
}
