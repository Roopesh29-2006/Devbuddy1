package com.proofix.agent.ui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One thing at a time: what the page may send while DevBuddy is busy, and the status line it shows. */
class BusyTest {

    final Events events = new Events();
    final Busy busy = new Busy(events);
    final UiInput input = new UiInput(busy);

    static Map<String, Object> running(String tag, int users) {
        return Map.of("state", "running", "tag", tag, "users", users);
    }

    List<Object> shown() {
        return events.of("busy").stream().map(e -> e.containsKey("text") ? e.get("text") : (Object) e.get("busy")).toList();
    }

    @Test
    void aQuestionMakesItBusyUntilTheChatLoopIsDone() {
        assertFalse(busy.busy());
        assertEquals(UiInput.Taken.ACCEPTED, input.ask("Can it handle 50 users?"));
        assertEquals(Busy.THINKING, busy.text());
        assertEquals(UiInput.Taken.BUSY, input.ask("and 100?"));
        assertEquals(UiInput.Taken.BUSY, input.prove("fix/x", null));
        assertEquals(UiInput.Taken.INVALID, input.ask(" "), "a bad question is still a bad question");
        assertEquals("Can it handle 50 users?", input.take().question());
        assertTrue(busy.busy(), "taking it is not finishing it");
        input.idle();
        assertFalse(busy.busy());
        assertNull(busy.text());
        assertEquals(UiInput.Taken.ACCEPTED, input.ask("and 100?"));
        input.end();
        assertEquals(UiInput.Taken.ENDED, input.ask("more?"));
    }

    @Test
    void theLineFollowsTheRunTheApprovalAndTheProof() {
        input.ask("q");
        events.emit("approval", Map.of("id", "a1"));
        events.emit("answered", Map.of("id", "a1", "yes", true));
        events.emit("progress", Map.of("state", "warmup", "tag", "stepup", "users", 10));
        events.emit("progress", running("stepup", 10));
        events.emit("progress", Map.of("state", "live", "tag", "stepup", "users", 10)); // the same line
        events.emit("level", Map.of("users", 10));
        events.emit("progress", running("experiment", 50));
        events.emit("level", Map.of("users", 50));
        events.emit("progress", running("before", 1));
        events.emit("approval", Map.of("id", "a2"));
        events.emit("answered", Map.of("id", "a2", "yes", false));
        events.emit("level", Map.of("users", 1));
        input.idle();
        events.emit("progress", running("stepup", 10)); // idle: nothing shown
        assertEquals(List.of(Busy.THINKING, Busy.WAITING, Busy.THINKING, "Warming up...", "Testing 10 users...", Busy.THINKING,
                "Experiment: testing 50 users...", Busy.THINKING, "Proof: testing 1 user...", Busy.WAITING, "Proof: testing 1 user...",
                Busy.THINKING, false), shown());
    }

    @Test
    void aProofFromThePageIsNamed() {
        assertEquals(UiInput.Taken.ACCEPTED, input.prove("fix/x", null));
        assertEquals("Proving fix/x...", busy.text());
        events.emit("proofStart", Map.of("what", "branch fix/x"));
        assertEquals("Proving branch fix/x...", busy.text());
        events.emit("progress", running("after", 25));
        assertEquals("Proof: testing 25 users...", busy.text());
        events.emit("level", Map.of("users", 25));
        assertEquals("Proving branch fix/x...", busy.text());
    }
}
