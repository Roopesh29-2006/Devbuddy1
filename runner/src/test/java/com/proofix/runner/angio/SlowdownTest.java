package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlowdownTest {

    private static long ms(double ms) {
        return Math.round(ms * 1e6);
    }

    @Test
    void theFalseAlarmsSeenOnFastPagesAreOnlySlower() {
        assertFalse(Slowdown.breaks(ms(12.6), ms(27.0)));
        assertFalse(Slowdown.breaks(ms(15.9), ms(38.0)));
        assertTrue(Slowdown.onlySlower(ms(12.6), ms(27.0)));
        assertTrue(Slowdown.onlySlower(ms(15.9), ms(38.0)));
    }

    @Test
    void aRiseOfExactlyFiftyMsBreaksAndJustUnderDoesNot() {
        assertTrue(Slowdown.breaks(ms(10), ms(60)));
        assertFalse(Slowdown.breaks(ms(10), ms(60) - 1));
        assertTrue(Slowdown.onlySlower(ms(10), ms(60) - 1));
        assertFalse(Slowdown.onlySlower(ms(10), ms(60)), "never both");
    }

    @Test
    void fromFiftyMsOnOnlyTheFactorMatters() {
        assertFalse(Slowdown.breaks(ms(50), ms(100)));
        assertTrue(Slowdown.breaks(ms(50), ms(100) + 1));
        assertFalse(Slowdown.breaks(ms(200), ms(400)), "a big rise that is not more than double");
        assertFalse(Slowdown.onlySlower(ms(200), ms(400)));
        assertTrue(Slowdown.breaks(ms(200), ms(900)));
    }

    @Test
    void withUsersTheRiseMustBeOnePeopleNotice() {
        long[][] healthy = {{ms(25), ms(108)}, {ms(27.4), ms(94.7)}}; // a healthy Flask page; CTFd's scoreboard
        for (long[] p : healthy) {
            assertFalse(Slowdown.breaks(p[0], p[1], Slowdown.USERS_MIN_RISE_MS));
            assertTrue(Slowdown.onlySlower(p[0], p[1], Slowdown.USERS_MIN_RISE_MS));
        }
        assertTrue(Slowdown.breaks(ms(10), ms(110), Slowdown.USERS_MIN_RISE_MS));
        assertFalse(Slowdown.breaks(ms(10), ms(110) - 1, Slowdown.USERS_MIN_RISE_MS));
    }

    @Test
    void aTinyRiseIsNotEvenWorthANote() {
        assertFalse(Slowdown.breaks(ms(1), ms(4)));
        assertFalse(Slowdown.onlySlower(ms(1), ms(4)));
    }
}
