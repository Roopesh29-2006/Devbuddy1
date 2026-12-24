package com.proofix.runner.angio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LatencyStatsTest {

    @Test
    void oneToHundred() {
        long[] v = new long[100];
        for (int i = 0; i < 100; i++) v[99 - i] = i + 1; // unsorted on purpose
        LatencyStats s = LatencyStats.of(v);
        assertEquals(new LatencyStats(100, 50, 50, 95, 99, 100), s);
    }

    @Test
    void nearestRankOnSmallSets() {
        assertEquals(new LatencyStats(1, 7, 7, 7, 7, 7), LatencyStats.of(new long[] {7}));
        // n=3: p50 rank ceil(1.5)=2 -> 20; p95 rank ceil(2.85)=3 -> 30
        assertEquals(new LatencyStats(3, 20, 20, 30, 30, 30), LatencyStats.of(new long[] {30, 10, 20}));
        // n=20: p95 rank 19
        long[] v = new long[20];
        for (int i = 0; i < 20; i++) v[i] = (i + 1) * 10L;
        assertEquals(190, LatencyStats.of(v).p95Nanos());
        assertEquals(100, LatencyStats.of(v).p50Nanos());
    }

    @Test
    void emptyIsAllZero() {
        assertEquals(new LatencyStats(0, 0, 0, 0, 0, 0), LatencyStats.of(new long[0]));
    }

    @Test
    void inputIsNotModified() {
        long[] v = {3, 1, 2};
        LatencyStats.of(v);
        assertEquals(3, v[0]);
    }
}
