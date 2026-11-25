package com.proofix.runner.graph.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RunQueriesTest {

    @Test
    void numbersInTheSummary() {
        assertEquals("53 calls per checkout", RunQueries.calls(52.97, "checkout"));
        assertEquals("1 call per checkout", RunQueries.calls(1.0, "checkout"));
        assertEquals("2.5 calls per request", RunQueries.calls(2.5, "request"));
        assertEquals("60%", RunQueries.pct(0.6));
        assertEquals("<1%", RunQueries.pct(0.004));
        assertEquals("0%", RunQueries.pct(0.0));
        assertEquals("<0.1 ms", RunQueries.ms(0.02));
        assertEquals("7.5 ms", RunQueries.ms(7.5));
        assertEquals("647 ms", RunQueries.ms(647.2));
    }
}
