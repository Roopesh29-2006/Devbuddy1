package com.proofix.agent.budget;

import com.proofix.agent.FakeClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The budget on a fake clock: no real waiting. */
class BudgetTest {

    @Test
    void fiveTestsThenNoMore() {
        FakeClock clock = new FakeClock();
        Budget b = new Budget(clock);
        for (int i = 0; i < 5; i++) {
            assertNull(b.refusal(Duration.ofSeconds(1)));
            b.start();
            clock.advance(Duration.ofSeconds(1));
            b.finish();
        }
        assertEquals(0, b.testsLeft());
        assertTrue(b.exhausted());
        assertEquals("the budget of 5 load tests per chat is used up", b.refusal(Duration.ofSeconds(1)));
    }

    @Test
    void tenMinutesOfTestingThenNoMore() {
        FakeClock clock = new FakeClock();
        Budget b = new Budget(clock);
        b.start();
        clock.advance(Duration.ofMinutes(9));
        assertEquals(Duration.ofMinutes(1), b.timeLeft(), "the running test counts as it runs");
        assertTrue(b.fits(Duration.ofSeconds(60)));
        assertFalse(b.fits(Duration.ofSeconds(61)));
        clock.advance(Duration.ofMinutes(2));
        b.finish();
        assertEquals(Duration.ZERO, b.timeLeft());
        assertEquals("the budget of 10 minutes of testing per chat is used up", b.refusal(Duration.ofSeconds(1)));
    }

    @Test
    void aResumedChatKeepsWhatItUsed() {
        Budget b = new Budget(new FakeClock(), 3, Duration.ofMinutes(7));
        assertEquals(2, b.testsLeft());
        assertEquals(Duration.ofMinutes(3), b.timeLeft());
        assertEquals("this test would take about 200 s but only 180 s of the 10-minute testing budget are left",
                b.refusal(Duration.ofSeconds(200)));
    }

    @Test
    void oneTestAtATime() {
        Budget b = new Budget(new FakeClock());
        b.start();
        assertThrows(IllegalStateException.class, b::start);
    }
}
