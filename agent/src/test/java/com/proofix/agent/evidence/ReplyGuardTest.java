package com.proofix.agent.evidence;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reply guard's pieces: unbacked numbers (target ignored) and the untested-suggestion check. */
class ReplyGuardTest {

    @Test
    void suggestionsWithoutALabelGetTheNote() {
        assertTrue(ReplyGuard.untestedSuggestion("Increase the pool to 50 connections."));
        assertTrue(ReplyGuard.untestedSuggestion("You could raise the pool size. That should help."));
        assertTrue(ReplyGuard.untestedSuggestion("Batch the database calls in one query"));
        assertTrue(ReplyGuard.untestedSuggestion("A bigger pool usually helps.\nSo increase the pool size."));
    }

    @Test
    void labelledSuggestionsGetNoNote() {
        assertFalse(ReplyGuard.untestedSuggestion("Proposed (untested) is not the label; proposed (untested): batch the calls."));
        assertFalse(ReplyGuard.untestedSuggestion("General advice, not measured in your app: raise the pool size."));
    }

    @Test
    void aNegatedChangeIsNotASuggestion() {
        assertFalse(ReplyGuard.untestedSuggestion("Don't just increase the pool; the cause is the 53 calls per checkout"));
        assertFalse(ReplyGuard.untestedSuggestion("Don’t just increase the pool."), "a curly apostrophe");
        assertFalse(ReplyGuard.untestedSuggestion("Do not raise the pool size."));
        assertFalse(ReplyGuard.untestedSuggestion("Increasing the pool would not help here."));
        assertFalse(ReplyGuard.untestedSuggestion("Never change the timeout blindly."));
        assertFalse(ReplyGuard.untestedSuggestion("Avoid raising the pool size."));
        assertFalse(ReplyGuard.untestedSuggestion("Rather than increasing the pool, look at the calls."));
        assertFalse(ReplyGuard.untestedSuggestion("Instead of a bigger pool, add nothing yet: change the pool later? It won't help."));
        assertFalse(ReplyGuard.untestedSuggestion("That won't fix the pool wait."));
    }

    @Test
    void statementsWithoutAChangeGetNoNote() {
        assertFalse(ReplyGuard.untestedSuggestion("The pool wait was 80% of the time at 50 users."));
        assertFalse(ReplyGuard.untestedSuggestion("Checkout held up to 50 users; see the report."));
        assertFalse(ReplyGuard.untestedSuggestion(null));
    }

    @Test
    void theTargetIsNotAnUnbackedNumber() {
        Ledger l = new Ledger();
        l.addToolResult(Map.of("p95Ms", 1137.0));
        assertEquals(List.of(), ReplyGuard.unbacked("Against your 1000 ms target the slowest 5% took 1137 ms.", l, 1000));
        assertEquals(List.of("1200 ms"), ReplyGuard.unbacked("It took 1200 ms.", l, 1000));
    }

    @Test
    void theCorrectionNamesTheNumbers() {
        assertTrue(ReplyGuard.correction(List.of("95%", "20%")).contains("95%, 20%"));
    }
}
