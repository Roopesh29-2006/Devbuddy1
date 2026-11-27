package com.proofix.agent.tools;

import com.proofix.agent.TestMap;
import com.proofix.agent.evidence.Ledger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** This chat's runs, test sessions, and runs from earlier chats marked as history. */
class ChatRunsTest {

    @TempDir
    Path tmp;

    @Test
    void aSessionIsTheStepUpWithoutItsLevel() {
        assertEquals("20261126-201500-abcdef", ChatRuns.session("20261126-201500-abcdef-users-100"));
        assertEquals("20261126-201500-abcdef", ChatRuns.session("20261126-201500-abcdef-users-005"));
        assertEquals("20261125-101500-abc123", ChatRuns.session("20261125-101500-abc123"), "a single test is its own session");
        assertEquals(null, ChatRuns.session(null));
    }

    @Test
    void theRunsOfStepUpAndExperimentResultsAreThisChats() {
        ChatRuns runs = new ChatRuns();
        runs.add(Map.of("ran", true, "levels", List.of(Map.of("users", 10, "runId", "a-users-010")), "runIds", List.of("a-users-010")));
        runs.add(Map.of("baselineRunIds", List.of("a-users-010"), "experimentRunIds", List.of("b-users-010")));
        assertTrue(runs.fromThisChat("a-users-010"));
        assertTrue(runs.fromThisChat("b-users-010"));
        assertFalse(runs.fromThisChat("c-users-010"));
        assertFalse(runs.fromThisChat(null));
    }

    @Test
    void runHotspotsMarksARunFromAnEarlierChatAndTheLedgerSkipsIt() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map.rl"));
        ChatRuns none = new ChatRuns();
        AgentTool hotspots = ReadTools.all(graph, none).get(3);
        Map<String, Object> old = hotspots.invoke(Map.of("runId", TestMap.RUN));
        assertEquals(false, old.get("fromThisChat"));
        assertEquals(ReadTools.HISTORY_NOTE, old.get("historyNote"));
        assertEquals("2026-11-25 10:15 (UTC)", old.get("date"));
        Ledger ledger = new Ledger();
        ledger.addToolResult(old);
        assertEquals(List.of(), ledger.values(), "numbers of an earlier chat's run are not evidence");

        ChatRuns ours = new ChatRuns();
        ours.add(Map.of("runIds", List.of(TestMap.RUN)));
        Map<String, Object> fresh = ReadTools.all(graph, ours).get(3).invoke(Map.of("runId", TestMap.RUN));
        assertEquals(true, fresh.get("fromThisChat"));
        assertFalse(fresh.containsKey("historyNote"));
        ledger.addToolResult(fresh);
        assertTrue(ledger.values().stream().anyMatch(v -> v.key().equals("avgMs") && v.value() == 420.0));
    }

    @Test
    void listRunsMarksEachRun() throws Exception {
        Path graph = TestMap.writeWithRun(tmp.resolve("map2.rl"));
        TestMap.addRun(graph, TestMap.nightRun("20261126-201500-abcdef-users-100", 100, 769, 1137));
        ChatRuns ours = new ChatRuns();
        ours.add(Map.of("runIds", List.of("20261126-201500-abcdef-users-100")));
        Map<String, Object> r = ReadTools.all(graph, ours).get(2).invoke(Map.of());
        List<?> list = (List<?>) r.get("runs");
        Map<?, ?> older = (Map<?, ?>) list.get(0);
        Map<?, ?> newer = (Map<?, ?>) list.get(1);
        assertEquals(false, older.get("fromThisChat"));
        assertEquals(true, newer.get("fromThisChat"));
        assertEquals("20261126-201500-abcdef", newer.get("session"));
        assertEquals(ReadTools.HISTORY_NOTE, r.get("historyNote"));
        Ledger ledger = new Ledger();
        ledger.addToolResult(r);
        assertTrue(ledger.values().stream().anyMatch(v -> v.key().equals("p95Ms") && v.value() == 1137.0));
        assertFalse(ledger.values().stream().anyMatch(v -> v.key().equals("p95Ms") && v.value() == 499.0));
    }
}
